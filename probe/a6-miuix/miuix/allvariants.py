import json, urllib.request
def get(u):
    return urllib.request.urlopen(u, timeout=40).read().decode("utf-8")
m = json.loads(get("https://repo1.maven.org/maven2/org/jetbrains/compose/foundation/foundation/1.10.3/foundation-1.10.3.module"))
print("all variants of foundation 1.10.3:")
for v in m["variants"]:
    print(" -", v["name"], "| available-at:", v.get("available-at", {}).get("url"), "| attrs:", {k:v2 for k,v2 in v.get("attributes",{}).items() if 'usage' in k or 'platform' in k or 'buildType' in k or 'agp' in k})
