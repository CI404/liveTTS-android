# -*- coding: utf-8 -*-
"""
A2 staging cross-check: prove the Kotlin port of the host-side maths and G2P
produces the same numbers as the Python reference, without an Android device.

It writes the inputs the Java harness needs (Harness.java) plus the expected
outputs computed here, then the harness writes its own outputs and cmp.py diffs
them.

    python kotlin_crosscheck.py            # generate data + expected outputs
    (compile/run Harness.java, see docs/tts/kotlin/INTEGRATION.md)
    python kotlin_crosscheck.py --compare  # diff Kotlin output vs expected

Data lives in probe/out/kotlin-check/data (not shipped).
"""
from __future__ import annotations

import json
import math
import os
import struct
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import g2p as g2p_mod  # noqa: E402

VITS = r"E:\liveTTS\vits\onnx\v2"
CARD = r"E:\liveTTS\entry\src\main\resources\rawfile\models\hk416"
DATA = os.path.join(HERE, "out", "kotlin-check", "data")

TOKENS = 67
SEED = 0x12345678


class Gauss:
    """Exact copy of probe/run_tts.py Gauss (kept local so this file is standalone)."""

    def __init__(self, seed: int = SEED) -> None:
        self.state = seed & 0xFFFFFFFF
        if self.state == 0:
            self.state = 123456789

    def next(self) -> float:
        s = self.state
        s = (s ^ (s << 13)) & 0xFFFFFFFF
        s = (s ^ (s >> 17)) & 0xFFFFFFFF
        s = (s ^ (s << 5)) & 0xFFFFFFFF
        self.state = s
        u1 = ((s >> 8) + 0.5) / 16777216.0
        s2 = (s ^ 0x9E3779B9) & 0xFFFFFFFF
        s2 = (s2 ^ (s2 << 13)) & 0xFFFFFFFF
        s2 = (s2 ^ (s2 >> 17)) & 0xFFFFFFFF
        s2 = (s2 ^ (s2 << 5)) & 0xFFFFFFFF
        u2 = ((s2 >> 8) + 0.5) / 16777216.0
        return math.sqrt(-2.0 * math.log(u1)) * math.cos(2.0 * math.pi * u2)


def write_float32(path: str, values) -> None:
    arr = np.asarray(values, dtype=np.float32).reshape(-1)
    with open(path, "wb") as f:
        f.write(arr.tobytes())


def write_int32(path: str, values) -> None:
    arr = np.asarray(values, dtype=np.int32).reshape(-1)
    with open(path, "wb") as f:
        f.write(arr.tobytes())


def main() -> int:
    compare = "--compare" in sys.argv
    os.makedirs(DATA, exist_ok=True)

    meta = json.load(open(os.path.join(CARD, "meta.json"), encoding="utf-8"))
    g = g2p_mod.load_from_meta(meta, os.path.join(CARD, "tts"))

    durations = json.load(open(r"E:\liveTTS\vits\onnx\hk416_mobile\durations.json", encoding="utf-8"))
    texts = [
        "おはよう、今日も一緒に頑張ろうね",
        "指揮官、準備ができました。",
        "おはよう",
        "ガンダム",
        "「こんにちは」",
        "123 456",
        "Hello World",
        "   ",
        "ーーー",
        "あ〜い",
        "  こんにちは  ",
        "ヴァイオリン",
        "っっっ",
        "おはよう　こんにちは",
        "あ" * 60,
    ]
    texts += [line["text"] for line in durations["lines"]]
    # one line per sentence; tabs would break the TSV, none of the card's text has tabs
    assert all("\t" not in t for t in texts)

    if compare:
        return compare_outputs(texts, g)

    # ---- dictionaries as TSV (Java harness fills G2P's maps reflectively)
    with open(os.path.join(DATA, "symbols.txt"), "w", encoding="utf-8", newline="\n") as f:
        for symbol in meta["symbols"]:
            f.write(symbol + "\n")

    kana_rows = json.load(open(os.path.join(CARD, "tts", "kana_phoneme.json"), encoding="utf-8"))
    with open(os.path.join(DATA, "kana.tsv"), "w", encoding="utf-8", newline="\n") as f:
        for row in kana_rows:
            f.write("\t".join([row["kana"]] + list(row["phonemes"])) + "\n")

    accent_rows = json.load(open(os.path.join(CARD, "tts", "accent_dict.json"), encoding="utf-8"))["entries"]
    with open(os.path.join(DATA, "accent.tsv"), "w", encoding="utf-8", newline="\n") as f:
        for row in accent_rows:
            f.write(row["w"] + "\t" + row["p"] + "\n")

    with open(os.path.join(DATA, "tests.txt"), "w", encoding="utf-8", newline="\n") as f:
        for text in texts:
            f.write(text + "\n")

    # ---- expected G2P output (reference implementation)
    with open(os.path.join(DATA, "expected_g2p.tsv"), "w", encoding="utf-8", newline="\n") as f:
        for text in texts:
            result = g.text_to_ids(g2p_mod.normalize(text))
            ids = ",".join(str(i) for i in result.ids)
            f.write(text + "\t" + result.phonemes + "\t" + ids + "\n")

    # ---- tensors for the host-side maths
    z = np.load(os.path.join(VITS, "v2_io.npz"))
    m_p = z["m_p"].astype(np.float32).reshape(-1)
    logs_p = z["logs_p"].astype(np.float32).reshape(-1)
    logw = z["logw"].astype(np.float32).reshape(-1)
    x_mask = z["x_mask"].astype(np.float32).reshape(-1)
    write_float32(os.path.join(DATA, "m_p.bin"), m_p)
    write_float32(os.path.join(DATA, "logs_p.bin"), logs_p)
    write_float32(os.path.join(DATA, "logw.bin"), logw)
    write_float32(os.path.join(DATA, "x_mask.bin"), x_mask)

    w_ceil = np.maximum(np.ceil(np.exp(logw.astype(np.float64)) * x_mask.astype(np.float64) * 1.0).astype(np.int64), 1)
    frames = int(w_ceil.sum())
    write_int32(os.path.join(DATA, "expected_wceil.bin"), w_ceil)

    m_exp = np.repeat(m_p.reshape(192, TOKENS), w_ceil, axis=1)
    logs_exp = np.repeat(logs_p.reshape(192, TOKENS), w_ceil, axis=1)

    write_float32(os.path.join(DATA, "expected_zp0.bin"), m_exp.astype(np.float32))

    rng = Gauss(SEED)
    noise = np.empty((192, frames), dtype=np.float64)
    for d in range(192):
        for t in range(frames):
            noise[d, t] = rng.next()
    noise_scale = float(np.float32(0.667))
    z_p = m_exp.astype(np.float64) + noise * np.exp(logs_exp.astype(np.float64)) * noise_scale
    write_float32(os.path.join(DATA, "expected_zp0667.bin"), z_p.astype(np.float32))

    rng2 = Gauss(SEED)
    with open(os.path.join(DATA, "expected_gauss.txt"), "w", encoding="utf-8", newline="\n") as f:
        for _ in range(8):
            f.write("%.17g\n" % rng2.next())

    print(f"data -> {DATA}")
    print(f"tokens={TOKENS} frames={frames} tests={len(texts)}")
    return 0


def compare_outputs(texts, g) -> int:
    ok = True

    with open(os.path.join(DATA, "kotlin_g2p.tsv"), encoding="utf-8") as f:
        kotlin_g2p = [line.rstrip("\n") for line in f]
    expected_g2p = []
    with open(os.path.join(DATA, "expected_g2p.tsv"), encoding="utf-8") as f:
        for text in texts:
            result = g.text_to_ids(g2p_mod.normalize(text))
            expected_g2p.append(text + "\t" + result.phonemes + "\t" + ",".join(str(i) for i in result.ids))
    if len(kotlin_g2p) != len(expected_g2p):
        print(f"G2P line count differs: kotlin={len(kotlin_g2p)} expected={len(expected_g2p)}")
        ok = False
    for index, (got, want) in enumerate(zip(kotlin_g2p, expected_g2p)):
        same = got == want
        ok &= same
        if not same:
            print(f"G2P DIFF case {index}")
            print(f"  kotlin  : {got!r}")
            print(f"  expected: {want!r}")
    print(f"G2P: {sum(1 for a, b in zip(kotlin_g2p, expected_g2p) if a == b)}/{len(expected_g2p)} cases identical")

    def read_ints(name: str):
        with open(os.path.join(DATA, name), "rb") as f:
            raw = f.read()
        return np.frombuffer(raw, dtype=np.int32)

    def read_floats(name: str):
        with open(os.path.join(DATA, name), "rb") as f:
            raw = f.read()
        return np.frombuffer(raw, dtype=np.float32).astype(np.float64)

    got_w = read_ints("kotlin_wceil.bin")
    exp_w = read_ints("expected_wceil.bin")
    same_w = got_w.shape == exp_w.shape and np.array_equal(got_w, exp_w)
    ok &= bool(same_w)
    print(f"w_ceil: identical={same_w} sum={int(got_w.sum())} expected_sum={int(exp_w.sum())}")

    for name in ["zp0", "zp0667"]:
        got = read_floats(f"kotlin_{name}.bin")
        exp = read_floats(f"expected_{name}.bin")
        if got.shape != exp.shape:
            print(f"{name}: shape {got.shape} vs {exp.shape}")
            ok = False
            continue
        diff = np.abs(got - exp)
        print(f"{name}: max_abs_diff={diff.max():.3e} mean_abs_diff={diff.mean():.3e} n={got.size}")
        ok &= bool(diff.max() <= 1e-6)

    got_gauss = [float(line) for line in open(os.path.join(DATA, "kotlin_gauss.txt"), encoding="utf-8")]
    exp_gauss = [float(line) for line in open(os.path.join(DATA, "expected_gauss.txt"), encoding="utf-8")]
    worst = max(abs(a - b) / max(1e-12, abs(b)) for a, b in zip(got_gauss, exp_gauss))
    print(f"gauss: max_rel_diff={worst:.3e}")
    ok &= worst <= 1e-12

    print(f"RESULT {'PASS' if ok else 'FAIL'}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
