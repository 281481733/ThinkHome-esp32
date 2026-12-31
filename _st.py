import urllib.request, json
from collections import Counter, defaultdict
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def get(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
j=json.loads(get("/api/state"))
print("ver",j.get("ver"),"up",j.get("uptime"),"gw",j.get("gw"),"devs",len(j["devs"]),"terms",len(j["terms"]))
print("gws",[(g["i"],g["ip"],g["n"],g["on"],g["dev"],g["hb"]) for g in j["gws"]])
print("devs by gw/ct:", dict(Counter((d["gw"],d["ct"]) for d in j["devs"])))
print("terms by gw/hw:", dict(Counter((t["gw"],hex(t["hw"])) for t in j["terms"])))
print("keys dev:", list(j["devs"][0].keys()))
print("keys term:", list(j["terms"][0].keys()))
# sample of every ct
seen={}
for d in j["devs"]:
    seen.setdefault((d["gw"],d["ct"]), d)
for k,d in sorted(seen.items()):
    print(k, {x:d.get(x) for x in ("t","f","r","s","ty","n","w","gw","cc")})
print("rooms",j.get("rooms"))
print("keys top:", list(j.keys()))
