import zipfile, os
p = r"E:\liveTTS-Android\probe\miuix\miuix-src.jar"
out = r"E:\liveTTS-Android\probe\miuix\src"
z = zipfile.ZipFile(p)
z.extractall(out)
print("extracted to", out)
