import urllib.request, re
c = urllib.request.urlopen("https://dl.google.com/dl/android/maven2/androidx/compose/compose-bom/2024.12.01/compose-bom-2024.12.01.pom", timeout=60).read().decode()
for name in ("ui","foundation","material3","runtime"):
    m = re.search(r"<artifactId>%s</artifactId>\s*<version>([^<]+)</version>" % name, c)
    print(name, "=", m.group(1) if m else "?")
