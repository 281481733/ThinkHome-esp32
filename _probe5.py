import urllib.request, json, time
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def req(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
def st():
    j=json.loads(req("/api/state")); return {d["t"]:d for d in j["devs"]}
def probe(t,msg,wait=4.0):
    before=st(); req("/api/raw?clear=1")
    r=req("/api/set?topic=%s&msg=%s"%(urllib.request.quote(t),urllib.request.quote(msg)))
    time.sleep(wait); after=st(); rr=json.loads(req("/api/raw"))
    frames=[]
    for c in rr["cap"]:
        if c["cmd"]!=0x90: frames.append(("cmd%02x"%c["cmd"],c["gw"],c["hex"])); continue
        h=c["hex"]; fam=h[24:26] if len(h)>=26 else ""
        frames.append((fam,c["gw"],h))
    print("### %-11s <- %-16s set=%s  state: %s -> %s  rawN=%d"%(t,msg,r[:30],before[t]["s"],after[t]["s"],rr["n"]))
    for f in frames[:10]: print("    ",f)
probe("curtain009","on",5.0)
probe("curtain009","off",4.0)
probe("speaker025","on",4.0)
probe("speaker025","off",3.0)
