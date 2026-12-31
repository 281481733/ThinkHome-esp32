import urllib.request, uuid, time, json
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
data=open("sketch/build/thinkhome_esp32_all_devices.ino.bin","rb").read()
print("bin",len(data))
b=uuid.uuid4().hex
body=b"--"+b.encode()+b'\r\nContent-Disposition: form-data; name="firmware"; filename="thinkhome.bin"\r\nContent-Type: application/octet-stream\r\n\r\n'+data+b"\r\n--"+b.encode()+b"--\r\n"
req=urllib.request.Request("http://192.168.x.x/api/ota",data=body,headers={"Content-Type":"multipart/form-data; boundary="+b})
try: print(op.open(req,timeout=120).read().decode())
except Exception as e: print("OTA_ERR",type(e).__name__,e)
for i in range(45):
    time.sleep(2)
    try:
        j=json.loads(op.open("http://192.168.x.x/api/state",timeout=4).read().decode("utf-8","replace"))
        if j.get("ver")=="20261231h":
            print("up",j.get("ver"),"uptime",j.get("uptime"),"gw",j.get("gw")); break
    except Exception as e: pass
