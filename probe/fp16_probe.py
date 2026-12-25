# -*- coding: utf-8 -*-
"""
A2 probe: is an fp16 vocoder worth it on Android?

The shipped ONNX exports are all float32 (measured: 0 float16 initializers in every
model), so the HarmonyOS trick - MindSpore `precisionMode='preferred_fp16'`, which
gave ~2x on the vocoder - has NO direct equivalent in ONNX Runtime. On Android the
only way to get half precision is to convert the graph offline first.

This script does exactly that and measures the result so the SPEC can say something
concrete instead of "fp16 should be faster".

    python fp16_probe.py

Note on interpreting the numbers: the PC here is x86-64. x86 has no fast native
fp16 arithmetic, so a PC fp16 benchmark mostly measures convert overhead and is
NOT predictive of armv8.2 (which has real fp16 FMA). The useful output of this
script is (a) whether the conversion succeeds at all, (b) the numerical damage,
(c) the file size. Speed must be re-measured on the phone.
"""
from __future__ import annotations

import os
import sys
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, ".pylibs"))   # onnxconverter-common lives here

VITS = r"E:\liveTTS\vits\onnx"
OUT = os.path.join(HERE, "out")


def main() -> int:
    import onnx
    from onnxconverter_common import float16
    import onnxruntime as ort

    src = os.path.join(VITS, "v2", "hk416.mel2wav.onnx")
    dst = os.path.join(OUT, "hk416.mel2wav.fp16.onnx")
    os.makedirs(OUT, exist_ok=True)

    print(f"source : {src}  ({os.path.getsize(src)/1024/1024:.2f} MB)")
    m = onnx.load(src, load_external_data=False)

    # keep_io_types=True -> graph internals become fp16 but the operators still
    # speak float32, so the Kotlin side keeps feeding float[] and reading float[].
    # Without it every input/output becomes float16 and the host code must
    # allocate Float16Buffer - a much bigger change for zero extra speed.
    for keep in (True, False):
        tag = "keep_io_types=True " if keep else "keep_io_types=False"
        t0 = time.perf_counter()
        try:
            m16 = float16.convert_float_to_float16(m, keep_io_types=keep)
        except Exception as e:                       # noqa: BLE001
            print(f"  {tag}: CONVERT FAILED  {type(e).__name__}: {e}")
            continue
        conv_ms = (time.perf_counter() - t0) * 1000
        if keep:
            onnx.save(m16, dst)
        print(f"  {tag}: ok in {conv_ms:.0f} ms", end="")
        if keep:
            print(f"  -> {dst}  ({os.path.getsize(dst)/1024/1024:.2f} MB)")
        else:
            print()

    # ---- numeric + speed check against the fp32 reference -------------------
    z = np.load(os.path.join(VITS, "v2", "v2_io.npz"))
    feed = {"z_p": z["z_p"], "y_mask": z["y_mask"], "sid": z["sid"]}

    def run(path: str, threads: int = 4) -> tuple[np.ndarray, float]:
        so = ort.SessionOptions()
        so.log_severity_level = 3
        so.intra_op_num_threads = threads
        s = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
        s.run(["audio"], feed)                        # warm up
        best = 1e9
        out = None
        for _ in range(3):
            t0 = time.perf_counter()
            (out,) = s.run(["audio"], feed)
            best = min(best, (time.perf_counter() - t0) * 1000)
        return np.asarray(out).reshape(-1), best

    print()
    a32, t32 = run(src)
    print(f"  fp32 mel2wav @4thr : {t32:8.1f} ms   peak={np.abs(a32).max():.4f}")
    if os.path.isfile(dst):
        a16, t16 = run(dst)
        d = np.abs(a32 - a16)
        snr = 10 * np.log10(np.mean(a32.astype(np.float64) ** 2) /
                            max(np.mean(d.astype(np.float64) ** 2), 1e-20))
        print(f"  fp16 mel2wav @4thr : {t16:8.1f} ms   peak={np.abs(a16).max():.4f}")
        print(f"  max_abs_err={d.max():.3e}   SNR={snr:.2f} dB   "
              f"speedup(x86, not predictive of ARM)={t32/t16:.2f}x")
    print()
    print("  Reminder: the PC is x86; ARMv8.2 fp16 is where the real win is.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
