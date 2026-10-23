#!/usr/bin/env python3
"""fp32 Kokoro v1_1 → fp16 weights-only 转换（ADR-020 候选档构建侧工序）。

要点：
- keep_io_types=True：输入/输出张量保持 fp32（sherpa-onnx 喂 tokens/voicess 均按 fp32 接口）。
- op_block_list：LayerNorm/Softmax 等对 fp16 数值敏感的算子保留 fp32 计算，
  权重仍转 fp16（mixed-precision）——防「静默 NaN/Inf」回归
  （呼应 r7 Kokoro int8 NaN 诊断先例：输出损坏必须可判别）。
- 产物命名 model.onnx：生产 SherpaKokoroTtsEngine 二选一装载序
  （model.int8.onnx → model.onnx）在 fp16 目录内直接命中，代码零改。

用法：
  python3 tools/convert-kokoro-fp16.py \
    models/tts/kokoro-multi-lang-v1_1/model.onnx \
    models/tts/kokoro-multi-lang-v1_1-fp16/model.onnx
"""
import os
import sys

import onnx
from onnxconverter_common import float16


def main() -> None:
    if len(sys.argv) != 3:
        print(__doc__)
        sys.exit(2)
    src, dst = sys.argv[1], sys.argv[2]
    if not os.path.isfile(src):
        print(f"[FAIL] 源不存在: {src}")
        sys.exit(1)

    print("[1/2] 加载 fp32 模型（load_external_data=True）…")
    model = onnx.load(src, load_external_data=True)

    block = [
        "LayerNormalization",
        "Softmax",
        "InstanceNormalization",
        "BatchNormalization",
        "GridSample",
    ]
    print("[2/2] 转 fp16（keep_io_types=True，敏感算子留 fp32）…")
    m16 = float16.convert_float_to_float16(
        model,
        keep_io_types=True,
        op_block_list=block,
    )

    os.makedirs(os.path.dirname(dst) or ".", exist_ok=True)
    onnx.save(m16, dst)
    src_mb = os.path.getsize(src) / 1048576
    dst_mb = os.path.getsize(dst) / 1048576
    print(f"[OK] {dst}  {dst_mb:.1f}MB（源 fp32 {src_mb:.1f}MB，-{(1 - dst_mb / src_mb) * 100:.0f}%）")


if __name__ == "__main__":
    main()
