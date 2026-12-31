import urllib.request, json, time
from collections import Counter
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
for i in range(24):
    time.sleep(3)
    try: j=json.loads(op.open("http://192.168.x.x/api/state",timeout=8).read().decode("utf-8","replace"))
    except Exception as e: print("t",i*3+3,"ERR",type(e).__name__); continue
    devs=j.get("devs",[])
    print("t",i*3+3,"up",j.get("uptime"),"gw",j.get("gw"),"/",j.get("gwall"),"devs",len(devs),"terms",len(j.get("terms",[])),"scn",j.get("scn"),"scenes",j.get("scenes"))
    if j.get("uptime",0)>60 and len(devs)>=118: break
print("ct:",Counter(d["ct"] for d in j["devs"]))
for d in j["devs"]:
    if d["ct"] in ("meter","curtain","music","strip"):
        print(d["t"],d["ct"],"gw",d["gw"],"r",d["r"],"tid",d.get("tid"),"sw",d.get("sw"),"s",d["s"])
