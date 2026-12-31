import urllib.request, json, time
from collections import Counter
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
for i in range(30):
    time.sleep(4)
    try: j=json.loads(op.open("http://192.168.x.x/api/state",timeout=8).read().decode("utf-8","replace"))
    except Exception as e: print("t",i*4+4,"ERR",type(e).__name__); continue
    if j.get("ver")!="20261231i": print("ver?",j.get("ver")); continue
    print("t",i*4+4,"up",j.get("uptime"),"gw",j.get("gw"),"/",j.get("gwall"),"devs",len(j.get("devs",[])),"terms",len(j.get("terms",[])), dict(Counter(d["ct"] for d in j["devs"])))
    if j.get("uptime",0)>50 and len(j.get("devs",[]))>=110: break
print("--- period devices ---")
for d in j["devs"]:
    if d["ct"] in ("meter","curtain","music","strip"):
        print(d["t"],d["ct"],"gw",d["gw"],"r",d["r"],"tid",d.get("tid"),"sw",d.get("sw"),"s",d["s"])
print("--- named/roomed ---")
for d in j["devs"]:
    if d.get("n") or d.get("rm"): print(d["t"],d["ct"],"gw",d["gw"],"n",d["n"],"rm",d["rm"],"tid",d.get("tid"))
