#!/usr/bin/env python3
"""Measure the TTS self-test WAVs pulled off the emulator (A7 gate C).

Usage:
    python docs/tts/evidence/verify_wav.py tts-selftest.wav tts-say.wav

For each file it prints sample rate / channels / bits / sample count / duration
/ peak / RMS / zero-ratio and compares against the two reference runs:

    baseline  : probe\\run_tts.py, noise_scale=0
                61184 samples = 2.774785 s @ 22050 Hz, peak 0.733715, RMS 0.183675
    onnx-only : probe\\run_tts.py, v2_io.npz input, Y=212
                54272 samples = 2.461315 s @ 22050 Hz, peak 0.760415, RMS 0.156838

The point of the gate is "the audio is not silence": RMS must be clearly above
0.01 and the file must decode as 16-bit mono 22050 Hz PCM of the expected
length. Exact peak/RMS equality is NOT required for the sampled-noise run
(noise_scale=0.667), so the tolerance column allows 5 % relative deviation and
reports the delta instead of failing the run.
"""
import sys
import wave

import numpy as np

BASELINE = {
    "samples": 61184,
    "duration_s": 61184 / 22050.0,
    "peak": 0.733715355,
    "rms": 0.183674778,
    "label": "e2e noise_scale=0 (A2 baseline)",
}


def measure(path):
    with wave.open(path, "rb") as handle:
        channels = handle.getnchannels()
        rate = handle.getframerate()
        width = handle.getsampwidth()
        frames = handle.getnframes()
        raw = handle.readframes(frames)
    if width != 2:
        raise SystemExit(f"{path}: expected 16-bit PCM, got {width * 8} bit")
    pcm = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32767.0
    if channels > 1:
        pcm = pcm.reshape(-1, channels).mean(axis=1)
    return {
        "path": path,
        "channels": channels,
        "rate": rate,
        "bits": width * 8,
        "samples": pcm.size,
        "duration_s": pcm.size / float(rate),
        "peak": float(np.max(np.abs(pcm))),
        "rms": float(np.sqrt(np.mean(pcm ** 2))),
        "mean": float(np.mean(pcm)),
        "zero_ratio": float(np.mean(pcm == 0.0)),
    }


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    failures = 0
    print(f"numpy {np.__version__}")
    for path in argv[1:]:
        m = measure(path)
        print()
        print(f"file      {m['path']}")
        print(f"fmt       {m['rate']} Hz, {m['channels']} ch, {m['bits']} bit PCM")
        print(f"samples   {m['samples']}")
        print(f"duration  {m['duration_s']:.6f} s")
        print(f"peak      {m['peak']:.6f}")
        print(f"rms       {m['rms']:.6f}")
        print(f"mean      {m['mean']:+.6f}")
        print(f"zero_ratio {m['zero_ratio']:.4f}")

        problems = []
        if m["rate"] != 22050:
            problems.append(f"sample rate {m['rate']} != 22050")
        if m["channels"] != 1:
            problems.append(f"channels {m['channels']} != 1")
        if m["rms"] < 0.01:
            problems.append(f"RMS {m['rms']:.6f} is near silence")
        if m["peak"] < 0.05:
            problems.append(f"peak {m['peak']:.6f} is near silence")

        b = BASELINE
        print(
            "vs baseline: samples {:+d}, duration {:+.6f} s, peak {:+.6f}, rms {:+.6f}".format(
                m["samples"] - b["samples"],
                m["duration_s"] - b["duration_s"],
                m["peak"] - b["peak"],
                m["rms"] - b["rms"],
            )
        )
        if m["samples"] != b["samples"]:
            problems.append(
                f"sample count {m['samples']} != baseline {b['samples']} "
                f"(duration {m['duration_s']:.6f} s vs {b['duration_s']:.6f} s)"
            )

        if problems:
            failures += 1
            print("RESULT    FAIL: " + "; ".join(problems))
        else:
            print("RESULT    PASS: 22050 Hz mono 16-bit, expected length, not silent")
    print()
    print("OVERALL   " + ("PASS" if failures == 0 else f"FAIL ({failures} file(s))"))
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
