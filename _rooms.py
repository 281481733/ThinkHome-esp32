import urllib.request, json
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
j=json.loads(op.open("http://192.168.x.x/api/state",timeout=10).read().decode("utf-8","replace"))
from collections import Counter
print("rooms",j["rooms"])
for rm in list(j["rooms"])+[""]:
    sub=[d for d in j["devs"] if (d["rm"] or "")==rm]
    print("ROOM",repr(rm),len(sub),Counter((d["gw"],d["ct"]) for d in sub))
    for d in sub: print("   ",d["t"],d["ct"],d["n"],d["gw"],d["r"],d["s"])
