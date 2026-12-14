import json,sys
for name in ["miuix","miuix-android"]:
    p = r"E:\liveTTS-Android\probe\miuix\%s.module" % name
    d = json.load(open(p, encoding="utf-8"))
    print("=== %s %s:%s:%s" % (name, d["component"]["group"], d["component"]["module"], d["component"]["version"]))
    for v in d["variants"]:
        print(" -- variant", v["name"])
        if "available-at" in v:
            print("    available-at:", v["available-at"]["url"])
        for dep in v.get("dependencies", []):
            print("    dep:", dep["group"], dep["module"], dep.get("version",{}).get("requires"))
