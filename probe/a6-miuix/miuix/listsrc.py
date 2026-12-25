import zipfile
p = r"E:\liveTTS-Android\probe\miuix\miuix-src.jar"
z = zipfile.ZipFile(p)
names = z.namelist()
print("entries:", len(names))
for n in names[:80]: print(n)
