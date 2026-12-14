import zipfile, re
p = r"E:\liveTTS-Android\probe\miuix\cmp-plugin.jar"
z = zipfile.ZipFile(p)
print("resources:", [n for n in z.namelist() if not n.endswith(".class")][:60])
hits = {}
for n in z.namelist():
    if not n.endswith(".class"): continue
    data = z.read(n)
    for m in re.finditer(rb"androidx[a-zA-Z0-9_.$]{0,60}", data):
        hits.setdefault(m.group().decode(), set()).add(n.split("/")[-1])
print("--- androidx strings")
for k in sorted(hits):
    print(k, "<-", sorted(hits[k])[:2])
