import zipfile, re
p = r"E:\liveTTS-Android\probe\miuix\cmp-plugin.jar"
z = zipfile.ZipFile(p)
names = [n for n in z.namelist() if n.endswith(".class")]
print("classes:", len(names))
hits = {}
for n in names:
    data = z.read(n)
    for m in re.finditer(rb"androidx\.compose\.[a-z0-9_.]*", data):
        hits.setdefault(m.group().decode(), set()).add(n)
for k in sorted(hits):
    print(k, "<-", list(hits[k])[:3])
