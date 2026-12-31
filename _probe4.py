import urllib.request, json, time
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def req(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
def st():
    j=json.loads(req("/api/state")); return {d["t"]:d for d in j["devs"]}
def probe(t,msg,wait=2.5):
    before=st(); req("/api/raw?clear=1")
    r=req("/api/set?topic=%s&msg=%s"%(urllib.request.quote(t),urllib.request.quote(msg)))
    time.sleep(wait); after=st(); rr=json.loads(req("/api/raw"))
    frames=[]
    for c in rr["cap"]:
        if c["cmd"]!=0x90: frames.append(("cmd%02x"%c["cmd"],c["gw"],c["hex"])); continue
        h=c["hex"]; fam=h[24:26] if len(h)>=26 else ""
        frames.append((fam,c["gw"],h))
    print("### %-11s <- %-20s set=%s  state: %s -> %s  rawN=%d"%(t,msg,r[:40],before[t]["s"],after[t]["s"],rr["n"]))
    for f in frames[:8]: print("    ",f)
probe("curtain009","pause")
probe("curtain009","off")
probe("speaker025","on#30")
probe("speaker025","off")
probe("ac005","set#2#26#0#0")
probe("ac005","pause") if False else None
