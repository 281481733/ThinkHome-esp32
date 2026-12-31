import urllib.request, json, time, sys
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
B="http://192.168.x.x"
def req(p): return op.open(B+p,timeout=10).read().decode("utf-8","replace")
def st():
    j=json.loads(req("/api/state")); return {d["t"]:d for d in j["devs"]}
def raw(): return json.loads(req("/api/raw"))
def probe(t,msg,wait=2.2):
    before=st()
    req("/api/raw?clear=1")
    t0=time.time()
    r=req("/api/set?topic=%s&msg=%s"%(urllib.request.quote(t),urllib.request.quote(msg)))
    time.sleep(wait)
    after=st(); rr=raw()
    frames=[]
    for c in rr["cap"]:
        if c["cmd"]!=0x90: frames.append(("cmd%02x"%c["cmd"],c["gw"],c["hex"])); continue
        h=c["hex"]
        fam=h[24:26] if len(h)>=26 else ""
        frames.append((fam,c["gw"],h))
    print("### %-11s <- %-20s set=%s  state: %s -> %s  rawN=%d"%(t,msg,r[:40],before[t]["s"],after[t]["s"],rr["n"]))
    for f in frames[:8]: print("    ",f)
    return before[t]["s"], after[t]["s"]

# switch tests
probe("light002","on"); probe("light002","off")
probe("light36002","on"); probe("light36002","off")
probe("light8002","off"); probe("light8002","on")
