import zipfile, io
p = r"E:\liveTTS-Android-miuix\probe\miuix\miuix-src.jar"
aar = r"E:\liveTTS-Android-miuix\probe\miuix\miuix-android-0.8.8.aar"
import os
if os.path.exists(aar):
    z = zipfile.ZipFile(aar)
    print("AAR entries:", [(i.filename, i.file_size) for i in z.infolist()])
else:
    print("aar missing:", aar)
