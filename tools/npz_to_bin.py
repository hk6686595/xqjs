"""把 PC 端训练好的 piece_mlp.npz 转成安卓端可零依赖读取的二进制（XQMLP1）。

用法：
    python tools/npz_to_bin.py [输入.npz] [输出.bin]

默认输入 ../PC端/xq/assets/piece_mlp.npz，默认输出
app/src/main/assets/piece_mlp.bin。

二进制布局（全部小端）：
    char[8]   magic = b"XQMLP1\\0\\0"
    int32     inputSize, hidden1, hidden2, classCount
    float32   temperature
    float32   mean[inputSize]
    float32   std[inputSize]
    float32   W1[inputSize * hidden1]      # 行优先，与 numpy 一致
    float32   b1[hidden1]
    float32   W2[hidden1 * hidden2]
    float32   b2[hidden2]
    float32   W3[hidden2 * classCount]
    float32   b3[classCount]
    int8      classes[classCount]
"""

from __future__ import annotations

import struct
import sys
from pathlib import Path

MAGIC = b"XQMLP1\x00\x00"

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_INPUT = ROOT.parent / "PC端" / "xq" / "assets" / "piece_mlp.npz"
DEFAULT_OUTPUT = ROOT / "app" / "src" / "main" / "assets" / "piece_mlp.bin"


def main(argv: list[str]) -> int:
    import numpy as np

    src = Path(argv[1]) if len(argv) > 1 else DEFAULT_INPUT
    dst = Path(argv[2]) if len(argv) > 2 else DEFAULT_OUTPUT

    data = np.load(src, allow_pickle=False)
    w1 = np.ascontiguousarray(data["W1"], dtype="<f4")
    b1 = np.ascontiguousarray(data["b1"], dtype="<f4")
    w2 = np.ascontiguousarray(data["W2"], dtype="<f4")
    b2 = np.ascontiguousarray(data["b2"], dtype="<f4")
    w3 = np.ascontiguousarray(data["W3"], dtype="<f4")
    b3 = np.ascontiguousarray(data["b3"], dtype="<f4")
    mean = np.ascontiguousarray(data["mean"], dtype="<f4")
    std = np.ascontiguousarray(data["std"], dtype="<f4")
    temperature = np.asarray(data["temperature"], dtype="<f4").reshape(())
    classes = np.ascontiguousarray(data["classes"], dtype="i1")

    input_size = int(w1.shape[0])
    hidden1 = int(w1.shape[1])
    hidden2 = int(w2.shape[1])
    class_count = int(w3.shape[1])
    if mean.size != input_size or std.size != input_size:
        raise ValueError("mean/std 尺寸与 W1 不匹配")
    if b1.size != hidden1 or w2.shape[0] != hidden1:
        raise ValueError("W1/b1/W2 尺寸不匹配")
    if b2.size != hidden2 or w3.shape[0] != hidden2:
        raise ValueError("W2/b2/W3 尺寸不匹配")
    if b3.size != class_count or classes.size != class_count:
        raise ValueError("W3/b3/classes 尺寸不匹配")

    dst.parent.mkdir(parents=True, exist_ok=True)
    with dst.open("wb") as f:
        f.write(MAGIC)
        f.write(struct.pack("<4i", input_size, hidden1, hidden2, class_count))
        f.write(temperature.tobytes())
        for arr in (mean, std, w1, b1, w2, b2, w3, b3):
            f.write(arr.tobytes())
        f.write(classes.tobytes())

    print(
        f"wrote {dst} ({dst.stat().st_size} bytes) "
        f"input={input_size} h1={hidden1} h2={hidden2} classes={class_count} "
        f"temperature={float(temperature):.4f}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
