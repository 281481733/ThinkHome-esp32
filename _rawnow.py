import urllib.request, json
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def req(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
r=json.loads(req("/api/raw"))
print("n",r["n"])
for c in r["cap"]:
    h=c["hex"]
    print(c["ms"],"gw",c["gw"],"cmd%02x"%c["cmd"],"tid",h[:16],"sub",h[22:24],"fam",h[24:26],"body",h[26:])
