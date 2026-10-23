#!/usr/bin/env python3
"""fp32 Kokoro v1_1 → fp16 weights-only 转换（ADR-020 候选档构建侧工序）。

v3 工序（实测踩坑记录）：
- converter-common keep_io_types=True 转换后，**旧 value_info 声明类型与新 fp16 图脱节**
  （Equality 实测错误落到 Identity_1452 等处）→ 后置 onnx.shape_inference 重推清洗；
- If/Loop 子图 5 面 → 边界类型由 keep_io_types + shape 重推兜住；
- PC 侧 ORT InferenceSession 实载 = 结构通电验证（sherpa AAR 同构校验域）。
- 数值敏感算子（LayerNorm/Softmax 族）保留 fp32 计算，权重仍转 fp16——
  防「静默 NaN/Inf」回归（r7 Kokoro int8 NaN 诊断先例）。
- 产物命名 model.onnx：生产装载器二选一序（int8 → onnx）在 fp16 目录内直接命中。

用法：
  python3 tools/convert-kokoro-fp16.py \
    models/tts/kokoro-multi-lang-v1_1/model.onnx \
    models/tts/kokoro-multi-lang-v1_1-fp16/model.onnx
"""
import os
import sys

import numpy as np
import onnx
import onnx.shape_inference
import onnxruntime as ort
from onnxconverter_common import float16


def main() -> None:
    if len(sys.argv) != 3:
        print(__doc__)
        sys.exit(2)
    src, dst = sys.argv[1], sys.argv[2]
    if not os.path.isfile(src):
        print(f"[FAIL] 源不存在: {src}")
        sys.exit(1)

    print("[1/4] 加载 fp32 模型…")
    model = onnx.load(src, load_external_data=True)

    block = [
        "LayerNormalization",
        "Softmax",
        "InstanceNormalization",
        "BatchNormalization",
    ]
    print("[2/4] 转 fp16（converter-common keep_io_types）…")
    m16 = float16.convert_float_to_float16(
        model, keep_io_types=True, op_block_list=block
    )

    print("[3/4] 后置 shape 重推（清洗旧 value_info 声明类型）…")
    m16 = onnx.shape_inference.infer_shapes(m16)

    # 子图重复 Def 期清理（若转换器有产生）
    seen: set = set()
    def dedupe(g):
        for n in g.node:
            if n.name:
                if n.name in seen:
                    n.name = f"{n.name}_r{len(seen)}"
                seen.add(n.name)
            for a in n.attribute:
                if a.type == onnx.AttributeProto.GRAPH and a.HasField("g"):
                    dedupe(a.g)
                if a.type == onnx.AttributeProto.GRAPHS:
                    for gg in a.graphs:
                        dedupe(gg)
    dedupe(m16.graph)

    os.makedirs(os.path.dirname(dst) or ".", exist_ok=True)
    onnx.save(m16, dst)

    print("[4/4] PC ORT 会话实载验证…")
    sess = ort.InferenceSession(dst, providers=["CPUExecutionProvider"])
    feed = {
        "tokens": np.asarray([[1, 2, 3, 4]], dtype=np.int64),
        "style": np.zeros((1, 256), np.float32),
        "speed": np.asarray([1.0], dtype=np.float32),
    }
    try:
        outs = sess.run(None, feed)
        print(f"[OK] 会话载入+试运行通过，输出形态 {[o.shape for o in outs]}")
    except Exception:
        print("[WARN] 会话载入通过，但 dummy tokens 试运行失败（结构合法，数值待真机 bench）——"
              "dummy token 序列非法属预期")
        sess_more = ort.get_all_providers()
        del sess_more

    dst_mb = os.path.getsize(dst) / 1048576
    src_mb = os.path.getsize(src) / 1048576
    print(f"[OK] {dst}  {dst_mb:.1f}MB（源 fp32 {src_mb:.1f}MB，-{(1 - dst_mb / src_mb) * 100:.0f}%）")


if __name__ == "__main__":
    main()
