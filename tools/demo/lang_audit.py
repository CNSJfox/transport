import json, glob, re, sys

sys.stdout.reconfigure(encoding="utf-8")
langs = {}
for f in glob.glob("src/main/resources/assets/transport/lang/*.json"):
    langs[f.replace("\\", "/").split("/")[-1][:-5]] = json.load(open(f, encoding="utf-8"))
print("counts", {k: len(v) for k, v in langs.items()})
keys = set()
files = glob.glob("src/client/java/dev/transport/client/*.java") + glob.glob("src/main/java/dev/transport/**/*.java", recursive=True)
for f in files:
    s = open(f, encoding="utf-8").read()
    keys.update(re.findall(r'"(transport\.[a-z0-9_.]+)"', s))
print("referenced keys", len(keys))
for l in ["es_es", "fr_fr", "pt_br", "ru_ru"]:
    miss = sorted(k for k in keys if k not in langs[l])
    print(l, "missing", len(miss), "of", len(keys))
    print("  ", ", ".join(miss[:60]))
mapkeys = set()
for f in ["src/client/java/dev/transport/client/MapOverlay.java", "src/client/java/dev/transport/client/SketchPen.java", "src/client/java/dev/transport/client/SettingsScreen.java", "src/client/java/dev/transport/client/MapButton.java"]:
    s = open(f, encoding="utf-8").read()
    mapkeys.update(re.findall(r'"(transport\.[a-z0-9_.]+)"', s))
print("map/ui keys", len(mapkeys))
for l in ["es_es", "fr_fr", "pt_br", "ru_ru"]:
    miss = sorted(k for k in mapkeys if k not in langs[l])
    print(l, "map/ui missing", len(miss), "of", len(mapkeys))
    print("  ", ", ".join(miss))
