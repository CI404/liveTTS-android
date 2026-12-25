import zipfile
base = r"E:\liveTTS-Android\app\build\outputs\apk\debug\app-debug.apk"
new  = r"E:\liveTTS-Android-miuix\app\build\outputs\apk\debug\app-debug.apk"
a = zipfile.ZipFile(base); b = zipfile.ZipFile(new)
ia = {i.filename: i.file_size for i in a.infolist()}
ib = {i.filename: i.file_size for i in b.infolist()}
print("baseline entries:", len(ia), "size:", sum(i.compress_size for i in a.infolist()))
print("new      entries:", len(ib), "size:", sum(i.compress_size for i in b.infolist()))
print("--- top new/removed files (by uncompressed size)")
for name in sorted(set(ib) - set(ia), key=lambda n: -ib[n])[:15]:
    print("  +", name, ib[name])
for name in sorted(set(ia) - set(ib), key=lambda n: -ia[n])[:10]:
    print("  -", name, ia[name])
print("--- largest size deltas")
deltas = []
for name in set(ia) & set(ib):
    d = ib[name] - ia[name]
    if abs(d) > 20000: deltas.append((d, name, ia[name], ib[name]))
for d, n, s1, s2 in sorted(deltas, reverse=True)[:15]:
    print("  %+d %s (%d -> %d)" % (d, n, s1, s2))
