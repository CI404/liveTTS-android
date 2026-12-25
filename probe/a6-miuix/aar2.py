import glob, zipfile, os
cands = glob.glob(os.path.expanduser(r"~\.gradle\caches\modules-2\files-2.1\top.yukonga.miuix.kmp\miuix-android\0.8.8\*\*.aar"))
print("found:", cands)
for aar in cands:
    size = os.path.getsize(aar)
    z = zipfile.ZipFile(aar)
    print("AAR bytes:", size)
    for i in z.infolist():
        print("   ", i.filename, i.file_size)
    if "classes.jar" in z.namelist():
        cj = zipfile.ZipFile(io_bytes := __import__("io").BytesIO(z.read("classes.jar")))
        tot = sum(i.file_size for i in cj.infolist())
        print("   classes.jar entries:", len(cj.infolist()), "uncompressed classes bytes:", tot)
