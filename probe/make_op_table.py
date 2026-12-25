# -*- coding: utf-8 -*-
"""Produce the op-coverage markdown table for docs/tts/kotlin/OPERATOR_COVERAGE.md."""
import json
import os
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
AAR = os.path.join(HERE, "out", "ort", "onnxruntime-android-1.32.0.aar")
INSPECT = os.path.join(HERE, "inspect_onnx.json")

models = {m["tag"]: m for m in json.load(open(INSPECT, encoding="utf-8"))}
ops = sorted(set(models["v2/text2dur"]["op_types"]) | set(models["v2/mel2wav"]["op_types"]))
archive = zipfile.ZipFile(AAR)
libs = {abi: archive.read("jni/%s/libonnxruntime.so" % abi) for abi in ("arm64-v8a", "x86_64")}

lines = ["| op | arm64-v8a hits | x86_64 hits |", "|---|---|---|"]
for op in ops:
    a = libs["arm64-v8a"].count(op.encode())
    b = libs["x86_64"].count(op.encode())
    lines.append("| `%s` | %d | %d |" % (op, a, b))
text = "\n".join(lines)
out = os.path.join(HERE, "out", "op_table.md")
open(out, "w", encoding="utf-8", newline="\n").write(text)
print("%d ops, table -> %s" % (len(ops), out))
print(text)
