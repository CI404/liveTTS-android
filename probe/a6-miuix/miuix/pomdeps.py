import urllib.request, re
def get(u):
    return urllib.request.urlopen(u, timeout=60).read().decode("utf-8", "replace")
for u in [
 "https://repo1.maven.org/maven2/org/jetbrains/compose/material3/material3-window-size-class/1.9.0/material3-window-size-class-1.9.0.pom",
 "https://repo1.maven.org/maven2/org/jetbrains/compose/ui/ui/1.10.3/ui-1.10.3.pom",
 "https://repo1.maven.org/maven2/org/jetbrains/androidx/navigationevent/navigationevent-compose/1.0.1/navigationevent-compose-1.0.1.pom",
 "https://repo1.maven.org/maven2/io/github/kyant0/shapes/1.2.0/shapes-1.2.0.pom",
]:
    try:
        c = get(u)
    except Exception as e:
        print("ERR", u, e); continue
    print("====", u.split("/")[-1])
    deps = re.findall(r"<groupId>([^<]+)</groupId>\s*<artifactId>([^<]+)</artifactId>\s*<version>([^<]+)</version>\s*<scope>runtime</scope>", c)
    for d in deps: print("   dep:", ":".join(d))
    dm = re.search(r"<dependencyManagement>.*?</dependencyManagement>", c, re.S)
    if dm: print("   [has dependencyManagement]")
