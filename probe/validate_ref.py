# -*- coding: utf-8 -*-
"""
A2 probe: prove the calling convention against the recorded reference tensors.

E:\\liveTTS\\vits\\onnx\\hk416\\test_io.npz  -> reference for the 3-stage chain
                                                encp -> dp -> mel2wav
E:\\liveTTS\\vits\\onnx\\v2\\v2_io.npz        -> reference for the 2-stage chain
                                                text2dur -> mel2wav

Both npz files were produced by whoever exported the models, so they are an
independent ground truth. If our numpy glue reproduces them to ~1e-5 we know
the tensor layout, the dimension order and the dtype are all correct - which is
exactly what the Kotlin port needs.

Usage: python validate_ref.py
"""
from __future__ import annotations

import os
import sys

import numpy as np
import onnxruntime as ort

VITS = r"E:\liveTTS\vits\onnx"
SESS_OPTS = ort.SessionOptions()
SESS_OPTS.log_severity_level = 3          # silence the CleanUnusedInitializers noise


def sess(path: str) -> ort.InferenceSession:
    return ort.InferenceSession(path, SESS_OPTS, providers=["CPUExecutionProvider"])


def cmp(name: str, got: np.ndarray, ref: np.ndarray) -> bool:
    got = np.asarray(got)
    ref = np.asarray(ref)
    if got.shape != ref.shape:
        # mel2wav may emit (1,1,N) while the npz stores (N,) - normalize rank
        if got.size == ref.size:
            got = got.reshape(ref.shape)
    if got.shape != ref.shape:
        print(f"    {name:<10} SHAPE MISMATCH got={got.shape} ref={ref.shape}")
        return False
    d = np.abs(got.astype(np.float64) - ref.astype(np.float64))
    mx = float(d.max())
    ok = mx < 1e-4
    print(f"    {name:<10} max_abs_err={mx:.3e}  ref_range=[{ref.min():.4f},{ref.max():.4f}]  {'OK' if ok else 'DIFF'}")
    return ok


def run_2stage() -> bool:
    print("[2-stage] text2dur -> mel2wav   (v2/)")
    z = np.load(os.path.join(VITS, "v2", "v2_io.npz"))

    t2d = sess(os.path.join(VITS, "v2", "hk416.text2dur.onnx"))
    m2w = sess(os.path.join(VITS, "v2", "hk416.mel2wav.onnx"))

    m_p, logs_p, x_mask, logw = t2d.run(
        ["m_p", "logs_p", "x_mask", "logw"],
        {"x": z["x"], "x_lengths": z["x_lengths"], "sid": z["sid"]},
    )
    ok = True
    ok &= cmp("m_p", m_p, z["m_p"])
    ok &= cmp("logs_p", logs_p, z["logs_p"])
    ok &= cmp("x_mask", x_mask, z["x_mask"])
    ok &= cmp("logw", logw, z["logw"])

    (audio,) = m2w.run(
        ["audio"],
        {"z_p": z["z_p"], "y_mask": z["y_mask"], "sid": z["sid"]},
    )
    ok &= cmp("audio", audio, z["audio"])
    return ok


def run_3stage() -> bool:
    print("[3-stage] encp -> dp -> mel2wav   (hk416/)")
    z = np.load(os.path.join(VITS, "hk416", "test_io.npz"))

    encp = sess(os.path.join(VITS, "hk416", "hk416.encp.onnx"))
    dp = sess(os.path.join(VITS, "hk416", "hk416.dp.onnx"))
    m2w = sess(os.path.join(VITS, "hk416", "hk416.mel2wav.onnx"))

    xh, m_p, logs_p, x_mask, g = encp.run(
        ["xh", "m_p", "logs_p", "x_mask", "g"],
        {"x": z["x"], "x_lengths": z["x_lengths"], "sid": z["sid"]},
    )
    ok = True
    ok &= cmp("xh", xh, z["xh"])
    ok &= cmp("m_p", m_p, z["m_p"])
    ok &= cmp("logs_p", logs_p, z["logs_p"])
    ok &= cmp("x_mask", x_mask, z["x_mask"])
    ok &= cmp("g", g, z["g"])

    (logw,) = dp.run(["logw"], {"xh": xh, "x_mask": x_mask, "g": g})
    ok &= cmp("logw", logw, z["logw"])

    (audio,) = m2w.run(["audio"], {"z_p": z["z_p"], "y_mask": z["y_mask"], "g": g})
    ok &= cmp("audio", audio, z["audio"])
    return ok


def main() -> int:
    print(f"onnxruntime {ort.__version__}")
    a = run_2stage()
    print()
    b = run_3stage()
    print()
    # Cross-check: are the two chains' encoder halves the same maths?
    print("[cross] 2-stage encoder vs 3-stage encoder (same x, different export)")
    z2 = np.load(os.path.join(VITS, "v2", "v2_io.npz"))
    z3 = np.load(os.path.join(VITS, "hk416", "test_io.npz"))
    for k in ["m_p", "logs_p", "x_mask", "logw"]:
        d = np.abs(z2[k].astype(np.float64) - z3[k].astype(np.float64)).max()
        print(f"    {k:<10} npz_vs_npz max_abs_diff={d:.3e}")
    print(f"    g only exists in 3-stage, shape={z3['g'].shape}")
    print()
    print(f"RESULT 2-stage={'PASS' if a else 'FAIL'}  3-stage={'PASS' if b else 'FAIL'}")
    return 0 if (a and b) else 1


if __name__ == "__main__":
    raise SystemExit(main())
