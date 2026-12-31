import urllib.request, json, time
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def req(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
def state():
    j=json.loads(req("/api/state"))
    return j, {d["t"]:d for d in j["devs"]}
j,devs=state()
print("ver",j["ver"],"gw",j["gw"],"devs",len(devs))
# device inventory
from collections import Counter
print("ct counts",Counter(d["ct"] for d in devs.values()))
# list devices by ct/gw
for ct in ("switch","dimmer","strip","curtain","ac","music"):
    print("==",ct)
    for d in sorted([x for x in devs.values() if x["ct"]==ct], key=lambda x:(x["gw"],x["t"])):
        print("  gw",d["gw"],d["t"],"r",d["r"],"s",d["s"],"n",d["n"])
