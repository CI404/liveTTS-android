import sys
paths = sys.argv[1:]
bad = False
for p in paths:
    data = open(p, "rb").read()
    bom = data.startswith(b"\xef\xbb\xbf")
    try:
        text = data.decode("utf-8")
        nonascii = [c for c in text if ord(c) > 0xFFFF]
    except UnicodeDecodeError as e:
        print("NOT UTF-8:", p, e); bad = True; continue
    emoji = [c for c in text if 0x1F000 <= ord(c) <= 0x1FAFF or 0x2600 <= ord(c) <= 0x27BF]
    print(("BOM!" if bom else "noBOM"), "emoji=%d" % len(emoji), "nonBMP=%d" % len(nonascii), p.split("\\")[-1])
    if bom or emoji: bad = True
sys.exit(1 if bad else 0)
