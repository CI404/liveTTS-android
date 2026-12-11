# -*- coding: utf-8 -*-
"""
A2 probe: dump the *real* IO spec of every VITS ONNX model we intend to ship on Android.

Everything printed here comes from onnxruntime + onnx.proto, nothing is guessed.

Usage:
    python inspect_onnx.py                 # all 4 models of vits/onnx/hk416
    python inspect_onnx.py <file.onnx> ...  # arbitrary models

Output is plain text on stdout, plus a machine-readable JSON next to this script
(inspect_onnx.json) so the doc can be regenerated from real data instead of memory.
"""
from __future__ import annotations

import json
import os
import sys
from typing import Any

import onnx
import onnxruntime as ort
from onnx import TensorProto

HERE = os.path.dirname(os.path.abspath(__file__))
PROBE_ROOT = os.path.dirname(HERE)                      # E:\liveTTS-Android
ONNX_ROOT = r"E:\liveTTS\vits\onnx"

# NOTE: E:\liveTTS\vits\onnx\hk416\ does NOT contain a text2dur.onnx. The only
# text2dur that exists is vits\onnx\v2\hk416.text2dur.onnx. That single fact
# decided the recommended chain (see docs/tts/ONNX_IO.md sec 1).
DEFAULT_MODELS = [
    ("v2/text2dur",       os.path.join(ONNX_ROOT, "v2", "hk416.text2dur.onnx")),
    ("v2/mel2wav",        os.path.join(ONNX_ROOT, "v2", "hk416.mel2wav.onnx")),
    ("hk416/encp",        os.path.join(ONNX_ROOT, "hk416", "hk416.encp.onnx")),
    ("hk416/dp",          os.path.join(ONNX_ROOT, "hk416", "hk416.dp.onnx")),
    ("hk416/mel2wav",     os.path.join(ONNX_ROOT, "hk416", "hk416.mel2wav.onnx")),
    ("mobile/encp",       os.path.join(ONNX_ROOT, "hk416_mobile", "hk416.encp.onnx")),
    ("mobile/dp",         os.path.join(ONNX_ROOT, "hk416_mobile", "hk416.dp.onnx")),
    ("mobile/mel2wav",    os.path.join(ONNX_ROOT, "hk416_mobile", "hk416.mel2wav.onnx")),
]

DTYPE_NAME = {
    TensorProto.FLOAT: "float32",
    TensorProto.UINT8: "uint8",
    TensorProto.INT8: "int8",
    TensorProto.UINT16: "uint16",
    TensorProto.INT16: "int16",
    TensorProto.INT32: "int32",
    TensorProto.INT64: "int64",
    TensorProto.STRING: "string",
    TensorProto.BOOL: "bool",
    TensorProto.FLOAT16: "float16",
    TensorProto.DOUBLE: "float64",
    TensorProto.UINT32: "uint32",
    TensorProto.UINT64: "uint64",
    TensorProto.BFLOAT16: "bfloat16",
}


def fmt_shape(shape: list) -> str:
    """Render a shape the way a Kotlin dev needs to read it.

    onnxruntime reports a dynamic dim either as a symbolic name string
    (e.g. 'batch') or as None when the exporter left it unnamed. Those two
    cases behave identically at runtime but must not be confused in a spec.
    """
    if shape is None:
        return "<unknown rank>"
    parts = []
    for d in shape:
        if isinstance(d, (int,)) and not isinstance(d, bool):
            parts.append(str(d))
        elif d is None:
            parts.append("None")          # dynamic, unnamed
        else:
            parts.append(f"{d}")          # dynamic, symbolic name
    return "[" + ", ".join(parts) + "]"


def is_dynamic(shape: list) -> bool:
    if shape is None:
        return True
    return any(not isinstance(d, int) or isinstance(d, bool) for d in shape)


def proto_opset(model: onnx.ModelProto) -> dict:
    out = {}
    for imp in model.opset_import:
        out[imp.domain or "ai.onnx"] = imp.version
    return out


def weight_dtypes(model: onnx.ModelProto) -> dict:
    """Count initializers by dtype so fp16-ness is a measured fact, not a guess."""
    counts: dict[str, int] = {}
    nbytes: dict[str, int] = {}
    for init in model.graph.initializer:
        name = DTYPE_NAME.get(init.data_type, str(init.data_type))
        counts[name] = counts.get(name, 0) + 1
        nbytes[name] = nbytes.get(name, 0) + int(init.ByteSize())
    return {"count": counts, "bytes": nbytes}


def io_dtype_from_graph(model: onnx.ModelProto) -> dict:
    """Graph-level value_info fallback in case ORT reports something odd."""
    d = {}
    for vi in list(model.graph.input) + list(model.graph.output):
        t = vi.type.tensor_type
        d[vi.name] = DTYPE_NAME.get(t.elem_type, str(t.elem_type))
    return d


def inspect_one(tag: str, path: str) -> dict:
    if not os.path.isfile(path):
        return {"tag": tag, "path": path, "error": "file not found"}

    size = os.path.getsize(path)
    model = onnx.load(path, load_external_data=False)
    opset = proto_opset(model)
    wdt = weight_dtypes(model)

    sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    inputs = []
    for i in sess.get_inputs():
        inputs.append({
            "name": i.name,
            "shape": i.shape,
            "shape_str": fmt_shape(i.shape),
            "dtype": i.type,
            "dynamic": is_dynamic(i.shape),
        })
    outputs = []
    for o in sess.get_outputs():
        outputs.append({
            "name": o.name,
            "shape": o.shape,
            "shape_str": fmt_shape(o.shape),
            "dtype": o.type,
            "dynamic": is_dynamic(o.shape),
        })

    # operator histogram: useful for the "does Android ORT support this" question
    ops: dict[str, int] = {}
    for n in model.graph.node:
        ops[n.op_type] = ops.get(n.op_type, 0) + 1

    n_f16 = wdt["count"].get("float16", 0)
    n_f32 = wdt["count"].get("float32", 0)

    # Interesting knobs: does the graph expose speaker id / scales / add_blank?
    inames = [i["name"] for i in inputs]
    def has(*cands) -> list:
        hits = []
        for c in cands:
            for nm in inames:
                if nm.lower() == c.lower() or c.lower() in nm.lower():
                    hits.append(nm)
                    break
        return hits

    meta_props = {}
    for mp in model.metadata_props:
        meta_props[mp.key] = mp.value

    return {
        "tag": tag,
        "path": path,
        "size_bytes": size,
        "size_mb": round(size / 1024 / 1024, 2),
        "opset": opset,
        "ir_version": model.ir_version,
        "producer": f"{model.producer_name} {model.producer_version}".strip(),
        "inputs": inputs,
        "outputs": outputs,
        "weight_dtype_count": wdt["count"],
        "weight_dtype_bytes": wdt["bytes"],
        "is_fp16": n_f16 > n_f32,
        "graph_input_dtype": io_dtype_from_graph(model),
        "op_types": dict(sorted(ops.items(), key=lambda kv: -kv[1])),
        "n_nodes": len(model.graph.node),
        "knobs": {
            "sid": has("sid", "speaker", "speaker_id"),
            "length_scale": has("length_scale"),
            "noise_scale": has("noise", "noise_scale", "noise_scale_w"),
            "add_blank": has("add_blank"),
        },
        "metadata_props": meta_props,
    }


def print_one(r: dict) -> None:
    print("=" * 78)
    if "error" in r:
        print(f"[{r['tag']}] {r['path']}")
        print(f"  ERROR: {r['error']}")
        return
    print(f"[{r['tag']}]  {os.path.basename(r['path'])}")
    print(f"  path        : {r['path']}")
    print(f"  size        : {r['size_mb']} MB ({r['size_bytes']} B)")
    print(f"  opset       : {r['opset']}   ir_version={r['ir_version']}   producer={r['producer']}")
    print(f"  fp16?       : {r['is_fp16']}   (initializers by dtype: {r['weight_dtype_count']})")
    print(f"  nodes       : {r['n_nodes']}")
    print("  --- INPUTS ---")
    for i in r["inputs"]:
        dyn = "DYNAMIC" if i["dynamic"] else "static "
        print(f"    {i['name']:<16} {i['shape_str']:<22} {i['dtype']:<12} {dyn}")
    print("  --- OUTPUTS ---")
    for o in r["outputs"]:
        dyn = "DYNAMIC" if o["dynamic"] else "static "
        print(f"    {o['name']:<16} {o['shape_str']:<22} {o['dtype']:<12} {dyn}")
    kn = r["knobs"]
    print(f"  --- KNOBS --- sid={kn['sid']} length_scale={kn['length_scale']} "
          f"noise_scale={kn['noise_scale']} add_blank={kn['add_blank']}")
    print(f"  --- OPS (top 20 of {len(r['op_types'])}) ---")
    items = list(r["op_types"].items())[:20]
    for k, v in items:
        print(f"    {k:<24} x{v}")
    if r["metadata_props"]:
        print(f"  --- metadata_props --- {r['metadata_props']}")


def main(argv: list[str]) -> int:
    if len(argv) > 1:
        targets = [(os.path.splitext(os.path.basename(p))[0], p) for p in argv[1:]]
    else:
        targets = list(DEFAULT_MODELS)

    print(f"onnxruntime {ort.__version__} / onnx {onnx.__version__} / python {sys.version.split()[0]}")
    print(f"providers   : {ort.get_available_providers()}")
    print()

    # The A2 brief listed hk416\hk416.text2dur.onnx as an existing asset. It is
    # not on disk. Report that explicitly instead of letting it look like a typo
    # in the doc later.
    phantom = os.path.join(ONNX_ROOT, "hk416", "hk416.text2dur.onnx")
    d = os.path.dirname(phantom)
    present = sorted(f for f in os.listdir(d) if f.endswith(".onnx")) if os.path.isdir(d) else []
    print(f"asset check : {phantom}")
    print(f"              exists = {os.path.isfile(phantom)}")
    print(f"              .onnx actually present in that dir: {present}")
    print()

    results = []
    for tag, path in targets:
        try:
            r = inspect_one(tag, path)
        except Exception as e:                       # noqa: BLE001 - probe must not die
            r = {"tag": tag, "path": path, "error": f"{type(e).__name__}: {e}"}
        results.append(r)
        print_one(r)
        print()

    out_json = os.path.join(HERE, "inspect_onnx.json")
    with open(out_json, "w", encoding="utf-8", newline="\n") as f:
        json.dump(results, f, ensure_ascii=False, indent=1)
    print(f"[written] {out_json}")
    return 0 if all("error" not in r for r in results) else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
