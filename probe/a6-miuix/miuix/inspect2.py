import json
p = r"E:\liveTTS-Android\probe\miuix\foundation.module"
d = json.load(open(p, encoding="utf-8"))
print("=== %s:%s:%s" % (d["component"]["group"], d["component"]["module"], d["component"]["version"]))
for v in d["variants"]:
    n = v["name"]
    if "android" not in n.lower() and "metadata" not in n.lower():
        continue
    print(" -- variant", n)
    if "available-at" in v:
        print("    available-at:", v["available-at"]["url"])
    for dep in v.get("dependencies", []):
        print("    dep:", dep["group"], dep["module"], dep.get("version",{}).get("requires"))
    for f in v.get("files", []):
        print("    file:", f.get("name"))
