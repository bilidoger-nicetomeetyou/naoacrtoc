#!/usr/bin/env python3
"""把 ModelScope 的 `iic/SenseVoiceSmall-onnx` 原始导出件转换为 sherpa-onnx 可装载形制。

背景（DEF-20，2026-10-27）
-------------------------
ModelScope 上的 FunASR 导出件（`model_quant.onnx`，241MB）与 sherpa-onnx 官方
成品包（GitHub Release，1.05GB）是**同一张计算图**，差别只在元数据：

  * sherpa-onnx `offline-sense-voice-model.cc` 用 `GetInputNames()` **动态**读输入名，
    因此 FunASR 的 `speech/speech_lengths/language/textnorm` 命名不影响装载；
  * 但 Init() 用 `SHERPA_ONNX_READ_META_DATA`（无默认值版）读取下列键，
    **缺一个就 `SHERPA_ONNX_EXIT(-1)`**（进程级退出，非异常）：
      vocab_size / lfr_window_size / lfr_window_shift / normalize_samples /
      with_itn / without_itn / lang_auto / lang_zh / lang_en / lang_ja /
      lang_ko / lang_yue / neg_mean / inv_stddev
  * `neg_mean`/`inv_stddev` 是 LFR 之后的 CMVN（FunASR 存在 `am.mvn` 里）；
    缺失时 ApplyCMVN 的 dim=0 → 归一化被静默跳过 → 声学失配、精度崩塌。

本脚本做的事
------------
1. 从 `am.mvn`（Kaldi 文本）解析 AddShift(560) / Rescale(560) → neg_mean / inv_stddev；
2. 把上面 14 个键写入 onnx `metadata_props`；
3. 由 `tokens.json` 生成 sherpa 的 `tokens.txt`（`token id`，id=列表下标，与输出维度
   25055 一一对应）；
4. 输出 `model.int8.onnx` + `tokens.txt`。

语言/文本规整 id 的取值（实测坐实，勿凭猜）
------------------------------------------
`language` 输入不是 token id，而是 16 项嵌入表的**语言槽位**：
首次用特殊 token id（24884 等）注入，ONNX Runtime 直接报
`idx=25016 must be within the inclusive range [-16,15]` —— 证明槽位只有 16 个。
故取 FunASR `lid_dict`：auto=0 / zh=3 / en=4 / yue=7 / ja=11 / ko=12，
itn：withitn=14 / woitn=15。

用法
----
    python3 tools/convert-sensevoice.py <src_dir> <out_dir>

  <src_dir> 需含 `model_quant.onnx` / `tokens.json` / `am.mvn`
  <out_dir> 产出 `model.int8.onnx` / `tokens.txt`
"""
import json
import os
import re
import sys

import onnx

# FunASR SenseVoice 的槽位常量（见模块 docstring 的实测依据）
LANG_SLOTS = {
    "lang_auto": 0,
    "lang_zh": 3,
    "lang_en": 4,
    "lang_yue": 7,
    "lang_ja": 11,
    "lang_ko": 12,
    "with_itn": 14,
    "without_itn": 15,
}

# LFR：FunASR config.yaml frontend_conf.lfr_m=7 / lfr_n=6
LFR_WINDOW = 7
LFR_SHIFT = 6

EXPECTED_VOCAB = 25055


def parse_am_mvn(path):
    """Kaldi am.mvn → (neg_mean, inv_stddev)，各 560 维（80 mel × 7 LFR）。"""
    text = open(path, encoding="utf-8", errors="ignore").read()
    groups = re.findall(r"\[(.*?)\]", text, re.S)
    vecs = [[float(x) for x in g.split()] for g in groups if len(g.split()) > 10]
    if len(vecs) < 2:
        raise SystemExit(f"[FAIL] am.mvn 解析失败：只找到 {len(vecs)} 个向量组")
    neg_mean, inv_std = vecs[0], vecs[1]
    if len(neg_mean) != len(inv_std):
        raise SystemExit(f"[FAIL] am.mvn 两向量维度不一致 {len(neg_mean)} vs {len(inv_std)}")
    return neg_mean, inv_std


def write_tokens(src_json, dst_txt):
    tokens = json.load(open(src_json, encoding="utf-8"))
    if len(tokens) != EXPECTED_VOCAB:
        raise SystemExit(f"[FAIL] tokens 数 {len(tokens)} != {EXPECTED_VOCAB}（与 CTC 输出维度不符）")
    with open(dst_txt, "w", encoding="utf-8") as f:
        for i, tok in enumerate(tokens):
            # 含空白字符的 token 用 <space> 占位（sherpa 以空白分列）
            if tok != tok.strip():
                tok = tok.replace(" ", "<space>")
            f.write(f"{tok} {i}\n")
    return len(tokens)


def main():
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    src, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)

    model_src = os.path.join(src, "model_quant.onnx")
    for f in ("model_quant.onnx", "tokens.json", "am.mvn"):
        if not os.path.isfile(os.path.join(src, f)):
            raise SystemExit(f"[FAIL] 缺源文件 {os.path.join(src, f)}")

    neg_mean, inv_std = parse_am_mvn(os.path.join(src, "am.mvn"))
    n_tokens = write_tokens(os.path.join(src, "tokens.json"), os.path.join(out, "tokens.txt"))

    m = onnx.load(model_src)
    # 幂等：先清掉同名旧键（重复 add 会产生重复 metadata）
    keep = [p for p in m.metadata_props if p.key not in
            ("vocab_size", "blank_id", "lfr_window_size", "lfr_window_shift",
             "normalize_samples", "neg_mean", "inv_stddev", *LANG_SLOTS)]
    del m.metadata_props[:]
    m.metadata_props.extend(keep)

    props = {
        "vocab_size": str(EXPECTED_VOCAB),
        "blank_id": "0",
        "lfr_window_size": str(LFR_WINDOW),
        "lfr_window_shift": str(LFR_SHIFT),
        "normalize_samples": "0",
        "neg_mean": ",".join(f"{v:.6g}" for v in neg_mean),
        "inv_stddev": ",".join(f"{v:.6g}" for v in inv_std),
    }
    props.update({k: str(v) for k, v in LANG_SLOTS.items()})
    for k, v in props.items():
        m.metadata_props.add(key=k, value=v)

    dst_model = os.path.join(out, "model.int8.onnx")
    onnx.save(m, dst_model)

    print(f"[OK] {dst_model} ({os.path.getsize(dst_model) // 1048576}MB)")
    print(f"[OK] {os.path.join(out, 'tokens.txt')} ({n_tokens} tokens)")
    print(f"[OK] CMVN 注入: neg_mean/inv_stddev 各 {len(neg_mean)} 维；"
          f"lfr={LFR_WINDOW}/{LFR_SHIFT}；lang=" + ",".join(f"{k}={v}" for k, v in LANG_SLOTS.items()))


if __name__ == "__main__":
    main()
