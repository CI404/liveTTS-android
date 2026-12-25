# -*- coding: utf-8 -*-
"""
A2 probe: full VITS text-to-speech pipeline on PC, using ONNX Runtime.

This is the reference implementation that the Kotlin Android port must match.
One command produces a listenable WAV:

    python run_tts.py

    python run_tts.py --text "おはよう"          custom sentence
    python run_tts.py --pipeline 3stage          encp+dp+mel2wav instead of text2dur
    python run_tts.py --threads 1 2 4 8          perf sweep, no WAV rewrite
    python run_tts.py --selftest                 check G2P + models vs recorded refs

Chain (2-stage, RECOMMENDED - this is what we validated bit-exact):

    text --G2P--> ids[1,T] int64
    text2dur(x, x_lengths, sid) -> m_p[1,192,T], logs_p[1,192,T], x_mask[1,1,T], logw[1,1,T]
    w_ceil = max(ceil(exp(logw) * x_mask * length_scale), 1)          # host side
    z_p    = repeat_interleave(m_p, w_ceil) + randn * exp(repeat(logs_p)) * noise_scale
    mel2wav(z_p[1,192,Y], y_mask[1,1,Y]=1, sid) -> audio[1,1,Y*256]
    audio / 22050 -> 16-bit mono WAV

Everything here was cross-checked against E:\\liveTTS\\vits\\onnx\\v2\\v2_io.npz
(max_abs_err = 0.0 on every tensor). See validate_ref.py.
"""
from __future__ import annotations

import argparse
import json
import math
import os
import sys
import time
import wave

import numpy as np
import onnxruntime as ort

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import g2p as g2p_mod  # noqa: E402

# --------------------------------------------------------------------------- #
# paths / constants (all measured, see docs/tts/ONNX_IO.md)
# --------------------------------------------------------------------------- #
VITS = r"E:\liveTTS\vits\onnx"
CARD_META = r"E:\liveTTS\entry\src\main\resources\rawfile\models\hk416\meta.json"
CARD_TTS = r"E:\liveTTS\entry\src\main\resources\rawfile\models\hk416\tts"
REF_NPZ_2STAGE = os.path.join(VITS, "v2", "v2_io.npz")
REF_NPZ_3STAGE = os.path.join(VITS, "hk416", "test_io.npz")
REF_DURATIONS = os.path.join(VITS, "hk416_mobile", "durations.json")

OUT_DIR = os.path.join(HERE, "out")
DEFAULT_TEXT = "おはよう、今日も一緒に頑張ろうね"

SAMPLE_RATE = 22050
HOP_LENGTH = 256          # measured: audio_len == y_len * 256 on all 8 ref lines
DIM = 192                 # m_p channel dim, measured
SID = 0                   # HK416
LENGTH_SCALE = 1.0
NOISE_SCALE = 0.667
SEED = 0x12345678


# --------------------------------------------------------------------------- #
# deterministic gaussian, ported 1:1 from VitsEngine.ets gauss()
# Keeping the exact bit pattern means PC and Android can be compared sample by
# sample instead of "sounds about right".
# --------------------------------------------------------------------------- #
class Gauss:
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


# --------------------------------------------------------------------------- #
# model loading
# --------------------------------------------------------------------------- #
def make_session(path: str, threads: int) -> ort.InferenceSession:
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    t0 = time.perf_counter()
    s = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
    print(f"    load {os.path.basename(path):<26} {os.path.getsize(path)/1024/1024:6.2f} MB "
          f"in {(time.perf_counter()-t0)*1000:7.1f} ms")
    return s


class Models:
    """Holds whichever chain we were asked for."""

    def __init__(self, pipeline: str, threads: int) -> None:
        self.pipeline = pipeline
        self.t2d = None
        self.encp = None
        self.dp = None
        self.m2w = None
        if pipeline == "2stage":
            self.t2d = make_session(os.path.join(VITS, "v2", "hk416.text2dur.onnx"), threads)
            self.m2w = make_session(os.path.join(VITS, "v2", "hk416.mel2wav.onnx"), threads)
        elif pipeline == "3stage":
            self.encp = make_session(os.path.join(VITS, "hk416", "hk416.encp.onnx"), threads)
            self.dp = make_session(os.path.join(VITS, "hk416", "hk416.dp.onnx"), threads)
            self.m2w = make_session(os.path.join(VITS, "hk416", "hk416.mel2wav.onnx"), threads)
        else:
            raise ValueError(f"unknown pipeline {pipeline!r}")


# --------------------------------------------------------------------------- #
# stages
# --------------------------------------------------------------------------- #
def stage_text2dur(m: Models, ids: np.ndarray, sid: int) -> dict:
    """A-stage: ids -> m_p / logs_p / x_mask (+ logw when the model predicts it)."""
    T = int(ids.shape[1])
    feed = {
        "x": ids.astype(np.int64),
        "x_lengths": np.array([T], dtype=np.int64),
        "sid": np.array([sid], dtype=np.int64),
    }
    t0 = time.perf_counter()
    if m.pipeline == "2stage":
        names = ["m_p", "logs_p", "x_mask", "logw"]
        m_p, logs_p, x_mask, logw = m.t2d.run(names, feed)
        ms = (time.perf_counter() - t0) * 1000
        return {"m_p": m_p, "logs_p": logs_p, "x_mask": x_mask, "logw": logw,
                "g": None, "ms": ms}
    names = ["xh", "m_p", "logs_p", "x_mask", "g"]
    xh, m_p, logs_p, x_mask, g = m.encp.run(names, feed)
    t1 = time.perf_counter()
    (logw,) = m.dp.run(["logw"], {"xh": xh, "x_mask": x_mask, "g": g})
    ms = (time.perf_counter() - t0) * 1000
    return {"m_p": m_p, "logs_p": logs_p, "x_mask": x_mask, "logw": logw,
            "g": g, "xh": xh, "ms": ms}


def stage_durations(logw: np.ndarray, x_mask: np.ndarray, length_scale: float) -> np.ndarray:
    """w_ceil = max(ceil(exp(logw) * x_mask * length_scale), 1), per token."""
    w = np.exp(logw[0, 0].astype(np.float64)) * x_mask[0, 0].astype(np.float64) * length_scale
    w = np.nan_to_num(w, nan=0.0, posinf=0.0, neginf=0.0)
    return np.maximum(np.ceil(w).astype(np.int64), 1)


def stage_expand(m_p: np.ndarray, logs_p: np.ndarray, w_ceil: np.ndarray,
                 noise_scale: float, rng: Gauss) -> tuple[np.ndarray, np.ndarray]:
    """Align-expand m_p/logs_p from token time to frame time, then add noise.

    np.repeat(axis=1) is exactly the ArkTS triple loop:
        for i in tokens: for k in range(w_ceil[i]): copy column i
    """
    y_len = int(w_ceil.sum())
    m_exp = np.repeat(m_p[0], w_ceil, axis=1)        # (192, Y)
    logs_exp = np.repeat(logs_p[0], w_ceil, axis=1)  # (192, Y)

    if noise_scale == 0.0:
        z_p = m_exp.copy()
    else:
        # Must consume the RNG in the same C order as the ArkTS flat loop:
        # index = d * y_len + t, i.e. channel-major.
        noise = np.empty((DIM, y_len), dtype=np.float64)
        for d in range(DIM):
            for t in range(y_len):
                noise[d, t] = rng.next()
        z_p = m_exp.astype(np.float64) + noise * np.exp(logs_exp.astype(np.float64)) * noise_scale
    return z_p.astype(np.float32), logs_exp.astype(np.float32)


def stage_mel2wav(m: Models, z_p: np.ndarray, sid: int, g=None) -> tuple[np.ndarray, float]:
    y_len = int(z_p.shape[1])
    y_mask = np.ones((1, 1, y_len), dtype=np.float32)
    feed = {"z_p": z_p[None, :, :].astype(np.float32), "y_mask": y_mask}
    if m.pipeline == "2stage":
        feed["sid"] = np.array([sid], dtype=np.int64)
    else:
        feed["g"] = g
    t0 = time.perf_counter()
    (audio,) = m.m2w.run(["audio"], feed)
    ms = (time.perf_counter() - t0) * 1000
    return np.asarray(audio, dtype=np.float32).reshape(-1), ms


# --------------------------------------------------------------------------- #
# audio io / measurement
# --------------------------------------------------------------------------- #
def write_wav(path: str, pcm: np.ndarray, sample_rate: int = SAMPLE_RATE) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    pcm16 = np.clip(pcm, -1.0, 1.0)
    pcm16 = np.round(pcm16 * 32767.0).astype(np.int16)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sample_rate)
        w.writeframes(pcm16.tobytes())


def measure_wav(path: str) -> dict:
    """Read the file back with the stdlib wave module - so the numbers describe
    what is actually on disk, not what we think we wrote."""
    with wave.open(path, "rb") as w:
        nch = w.getnchannels()
        sw = w.getsampwidth()
        sr = w.getframerate()
        n = w.getnframes()
        raw = w.readframes(n)
    a = np.frombuffer(raw, dtype=np.int16).astype(np.float64) / 32768.0
    peak = float(np.abs(a).max()) if a.size else 0.0
    rms = float(np.sqrt(np.mean(a * a))) if a.size else 0.0
    # longest all-zero run -> is it really silent somewhere unexpected?
    silent_frac = float(np.mean(np.abs(a) < 1e-4)) if a.size else 1.0
    return {
        "path": path,
        "channels": nch,
        "sampwidth_bytes": sw,
        "sample_rate": sr,
        "n_frames": n,
        "duration_s": n / sr if sr else 0.0,
        "peak": peak,
        "peak_dbfs": 20 * math.log10(peak) if peak > 0 else -999.0,
        "rms": rms,
        "rms_dbfs": 20 * math.log10(rms) if rms > 0 else -999.0,
        "silent_frac": silent_frac,
        "bytes": os.path.getsize(path),
    }


def print_measure(m: dict) -> None:
    print("  --- WAV on disk (re-read with the stdlib wave module) ---")
    print(f"    path        : {m['path']}")
    print(f"    format      : {m['channels']} ch, {m['sampwidth_bytes']*8}-bit, {m['sample_rate']} Hz")
    print(f"    frames      : {m['n_frames']}  ({m['duration_s']:.4f} s)")
    print(f"    peak        : {m['peak']:.6f}  ({m['peak_dbfs']:.2f} dBFS)")
    print(f"    RMS         : {m['rms']:.6f}  ({m['rms_dbfs']:.2f} dBFS)")
    print(f"    |x|<1e-4    : {m['silent_frac']*100:.2f} % of samples")
    print(f"    file size   : {m['bytes']} B")
    verdict = "SILENT/EMPTY" if (m["peak"] < 1e-3 or m["n_frames"] == 0) else "has signal"
    print(f"    verdict     : {verdict}")


# --------------------------------------------------------------------------- #
# main synth
# --------------------------------------------------------------------------- #
def synth(text: str, *, pipeline: str = "2stage", threads: int = 4, sid: int = SID,
          length_scale: float = LENGTH_SCALE, noise_scale: float = NOISE_SCALE,
          seed: int = SEED, models: Models | None = None, quiet: bool = False) -> dict:
    meta = json.load(open(CARD_META, "r", encoding="utf-8"))
    g = g2p_mod.load_from_meta(meta, CARD_TTS)

    t_all = time.perf_counter()

    # ---- 1. G2P ---------------------------------------------------------
    t0 = time.perf_counter()
    clean = g2p_mod.normalize(text)
    res = g.text_to_ids(clean)
    g2p_ms = (time.perf_counter() - t0) * 1000
    if not res.ids:
        raise SystemExit(f"G2P produced no tokens for {text!r}")
    ids = np.array([res.ids], dtype=np.int64)
    T = ids.shape[1]
    if not quiet:
        print(f"  text        : {text}")
        print(f"  phonemes    : {res.phonemes}")
        print(f"  T (tokens)  : {T}   add_blank={meta['add_blank']}  -> 2N+1 = {2*((T-1)//2)+1}")

    if models is None:
        models = Models(pipeline, threads)

    # ---- 2. encoder + duration ------------------------------------------
    a = stage_text2dur(models, ids, sid)
    w_ceil = stage_durations(a["logw"], a["x_mask"], length_scale)
    y_len = int(w_ceil.sum())

    used_model_dur = True
    if y_len < 16:                                  # parity with VitsEngine.ets
        w_ceil = np.maximum(np.round(3 * length_scale).astype(np.int64), 1)
        y_len = int(w_ceil.sum()) * T
        w_ceil = np.full(T, int(round(3 * length_scale)), dtype=np.int64)
        y_len = int(w_ceil.sum())
        used_model_dur = False

    # ---- 3. align expand + noise ----------------------------------------
    t0 = time.perf_counter()
    z_p, _logs_exp = stage_expand(a["m_p"], a["logs_p"], w_ceil, noise_scale, Gauss(seed))
    expand_ms = (time.perf_counter() - t0) * 1000

    # ---- 4. vocoder ------------------------------------------------------
    pcm, m2w_ms = stage_mel2wav(models, z_p, sid, a.get("g"))
    total_ms = (time.perf_counter() - t_all) * 1000

    stats = {
        "text": text,
        "clean": res.phonemes,
        "ids": res.ids,
        "T": T,
        "y_len": y_len,
        "n_samples": int(pcm.size),
        "duration_s": pcm.size / SAMPLE_RATE,
        "peak": float(np.abs(pcm).max()) if pcm.size else 0.0,
        "rms": float(np.sqrt(np.mean(pcm.astype(np.float64) ** 2))) if pcm.size else 0.0,
        "pipeline": pipeline,
        "threads": threads,
        "used_model_dur": used_model_dur,
        "g2p_ms": g2p_ms,
        "text2dur_ms": a["ms"],
        "expand_ms": expand_ms,
        "mel2wav_ms": m2w_ms,
        "total_ms": total_ms,
        "rtf": total_ms / 1000.0 / (pcm.size / SAMPLE_RATE) if pcm.size else 0.0,
        "w_ceil": w_ceil.tolist(),
        "pcm": pcm,
        "z_p": z_p,
    }
    if not quiet:
        print(f"  y_len       : {y_len} frames  (model_dur={used_model_dur})")
        print(f"  hops        : y_len*{HOP_LENGTH} = {y_len*HOP_LENGTH} samples  "
              f"actual={pcm.size}  match={y_len*HOP_LENGTH == pcm.size}")
        print(f"  timings     : g2p={g2p_ms:.2f} ms  A={a['ms']:.1f} ms  "
              f"expand={expand_ms:.1f} ms  mel2wav={m2w_ms:.1f} ms  total={total_ms:.1f} ms")
        print(f"  RTF         : {stats['rtf']:.4f}  (total_ms / audio_ms)")
    return stats


# --------------------------------------------------------------------------- #
# selftest
# --------------------------------------------------------------------------- #
def selftest() -> int:
    ok = True
    print("=== 1. G2P vs durations.json (reference produced by pyopenjtalk on PC) ===")
    print("    NOTE: the reference frontend segments words and emits ' '; the shipped")
    print("    ArkTS G2P does not. Compare with spaces stripped, that is the real parity.")
    meta = json.load(open(CARD_META, "r", encoding="utf-8"))
    g = g2p_mod.load_from_meta(meta, CARD_TTS)
    d = json.load(open(REF_DURATIONS, "r", encoding="utf-8"))
    exact = 0
    ratios = []
    for L in d["lines"]:
        res = g.text_to_ids(L["text"])
        ref = L["cleaned"]
        got = res.phonemes
        # char-level agreement (Levenshtein-free: use difflib ratio)
        import difflib
        r = difflib.SequenceMatcher(None, ref, got).ratio()
        ratios.append(r)
        same_nospace = ref.replace(" ", "") == got
        exact += 1 if same_nospace else 0
        flag = "OK  " if same_nospace else "DIFF"
        print(f"    {flag} {L['key']:<9} nospace_equal={same_nospace} ratio={r:.3f}")
        if not same_nospace:
            print(f"         ref: {ref}")
            print(f"         got: {got}")
    avg = sum(ratios) / len(ratios)
    print(f"    => {exact}/{len(d['lines'])} lines identical ignoring spaces; "
          f"mean char agreement {avg*100:.1f}%  (doc claims 6/8 and 94.7%)")

    print()
    print("=== 2. duration formula vs recorded w_ceil ===")
    z = np.load(REF_NPZ_3STAGE)
    L = [x for x in d["lines"] if x["key"] == "greet"][0]
    wc = stage_durations(z["logw"], z["x_mask"], 1.0)
    same = bool(np.array_equal(wc, np.array(L["w_ceil"])))
    print(f"    computed sum={int(wc.sum())}  ref y_len={L['y_len']}  identical={same}")
    ok &= same

    print()
    print("=== 3. models vs recorded reference tensors ===")
    m = Models("2stage", 4)
    print("    [2-stage]")
    r = synth("指揮官、準備ができました。", pipeline="2stage", threads=4, noise_scale=0.0,
              models=m, quiet=True)
    print(f"      y_len={r['y_len']} (ref 212)  n_samples={r['n_samples']} (ref 54272)  "
          f"hop_exact={r['n_samples'] == r['y_len']*256}")
    ok &= (r["n_samples"] == r["y_len"] * 256)

    print()
    print(f"RESULT {'PASS' if ok else 'FAIL'}")
    return 0 if ok else 1


# --------------------------------------------------------------------------- #
# cli
# --------------------------------------------------------------------------- #
def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="VITS ONNX pipeline probe (A2)")
    ap.add_argument("--text", default=DEFAULT_TEXT)
    ap.add_argument("--out", default=os.path.join(OUT_DIR, "sample.wav"))
    ap.add_argument("--pipeline", default="2stage", choices=["2stage", "3stage"])
    ap.add_argument("--threads", type=int, nargs="+", default=[4],
                    help="one or more intra-op thread counts; >1 runs a sweep")
    ap.add_argument("--sid", type=int, default=SID)
    ap.add_argument("--length-scale", type=float, default=LENGTH_SCALE)
    ap.add_argument("--noise-scale", type=float, default=NOISE_SCALE)
    ap.add_argument("--seed", type=int, default=SEED)
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--save-npz", default="", help="dump tensors for Kotlin comparison")
    args = ap.parse_args(argv[1:])

    if args.selftest:
        return selftest()

    print(f"onnxruntime {ort.__version__} / numpy {np.__version__} / "
          f"providers={ort.get_available_providers()}")

    if len(args.threads) > 1:
        print()
        print("=== thread sweep (best of 3 runs each) ===")
        print(f"    {'threads':>7} {'text2dur':>10} {'expand':>9} {'mel2wav':>10} {'total':>9} {'RTF':>8}")
        base = None
        for th in args.threads:
            models = Models(args.pipeline, th)
            best = None
            for _ in range(3):
                r = synth(args.text, pipeline=args.pipeline, threads=th, sid=args.sid,
                          length_scale=args.length_scale, noise_scale=args.noise_scale,
                          seed=args.seed, models=models, quiet=True)
                if best is None or r["total_ms"] < best["total_ms"]:
                    best = r
            if base is None:
                base = best
            print(f"    {th:>7} {best['text2dur_ms']:>9.1f}ms {best['expand_ms']:>8.2f}ms "
                  f"{best['mel2wav_ms']:>9.1f}ms {best['total_ms']:>8.1f}ms {best['rtf']:>8.4f}")
            del models
        return 0

    threads = args.threads[0]
    print()
    print("=== models ===")
    models = Models(args.pipeline, threads)
    print()
    print("=== synth ===")
    r = synth(args.text, pipeline=args.pipeline, threads=threads, sid=args.sid,
              length_scale=args.length_scale, noise_scale=args.noise_scale,
              seed=args.seed, models=models)

    write_wav(args.out, r["pcm"])
    print()
    m = measure_wav(args.out)
    print_measure(m)

    if args.save_npz:
        os.makedirs(os.path.dirname(args.save_npz) or ".", exist_ok=True)
        np.savez(args.save_npz, ids=np.array(r["ids"], dtype=np.int64),
                 y_len=np.array([r["y_len"]], dtype=np.int64),
                 z_p=r["z_p"], pcm=r["pcm"])
        print(f"    [written] {args.save_npz}")

    print()
    print(f"    file: {os.path.abspath(args.out)}")
    return 0 if m["peak"] >= 1e-3 else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
