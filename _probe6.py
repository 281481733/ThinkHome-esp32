import urllib.request, json, time
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def req(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
j=json.loads(req("/api/state"))
mets=[d for d in j["devs"] if d["ct"]=="meter"][:6]
for d in mets: print("meter",d["t"],d["r"],d.get("tid"),d["n"],d["s"])
req("/api/raw?clear=1")
print(req("/api/meter"))
time.sleep(6)
r=json.loads(req("/api/raw"))
print("n",r["n"])
for c in r["cap"][:40]:
    h=c["hex"]
    print(c["gw"],"cmd%02x"%c["cmd"],"tid",h[:16],"sub",h[22:24],"fam",h[24:26],"body",h[26:])
