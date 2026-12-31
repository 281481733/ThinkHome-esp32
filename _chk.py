import urllib.request, json
from collections import Counter
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
j=json.loads(op.open("http://192.168.x.x/api/state",timeout=10).read().decode("utf-8","replace"))
print("up",j["uptime"],"gw",j["gw"],"devs",len(j["devs"]),"terms",len(j["terms"]))
print(Counter((d["gw"],d["ct"]) for d in j["devs"]))
print("--- named or roomed ---")
for d in j["devs"]:
    if d.get("n") or d.get("rm"): print(d["gw"],d["ct"],d["t"],"name=",d["n"],"rm=",d["rm"],"s=",d["s"],"sw=",d.get("sw"))
print("--- switches ---")
for d in j["devs"]:
    if d["ct"]=="switch": print(d["gw"],d["t"],"r",d["r"],"n",d["n"],"rm",d["rm"],"s",d["s"])
print("--- terms ---")
for t in j["terms"]: print(t["gw"],t["t"],hex(t["hw"]),"phy",t["phy"],"n",t["n"],"on",t["on"])
