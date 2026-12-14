import urllib.request, re
def get(u):
    return urllib.request.urlopen(u, timeout=60).read().decode("utf-8","replace")
for v in ["2026.02.01","2026.03.00","2026.03.01","2026.04.01","2026.05.00"]:
    try:
        c = get("https://dl.google.com/dl/android/maven2/androidx/compose/compose-bom/%s/compose-bom-%s.pom" % (v,v))
    except Exception as e:
        print(v, "ERR", e); continue
    found = {}
    for m in re.finditer(r"<artifactId>(ui|foundation|material3|runtime)</artifactId>\s*<version>([^<]+)</version>", c):
        found[m.group(1)] = m.group(2)
    print(v, found)
