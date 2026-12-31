#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
ThinkHome(HA) <-> 巴法云 MQTT 桥接脚本

自动在 Home Assistant 中发现「灯泡 CH1~CH8」实体，映射到巴法云主题 light002~light009：
  - 巴法云 light002/set 收到 on/off -> 调用 HA light.turn_on / light.turn_off
  - HA 实体状态变化 -> 发布 on/off 到 light002 同步云端

使用前：
  1) pip install paho-mqtt
  2) 在 HA 左下角头像 -> 个人资料 -> 长期访问令牌 -> 创建令牌，复制填入 HA_TOKEN
  3) 在巴法云控制台复制用户私钥 UID，填入 BEMFA_UID
  4) python thinkhome_bemfa_bridge.py
"""

import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

try:
    import paho.mqtt.client as mqtt
except ImportError:
    sys.exit("缺少依赖，请先执行：pip install paho-mqtt")

# ======================= 只需修改下面 3 项 =======================
HA_URL = "http://192.168.x.x:8123"
HA_TOKEN = ""          # HA 长期访问令牌
BEMFA_UID = ""         # 巴法云用户私钥 UID
DEVICE_HINT = "0D2D"   # 优先接管哪台设备（客厅那台 HW_0x0008 (0D2D)）
# ===============================================================

MQTT_HOST = "bemfa.com"
MQTT_PORT = 9501
# 巴法云按主题后三位识别品类，灯具须以 002 结尾
TOPICS = ["light002"] + [f"light{i}002" for i in range(1, 8)]  # light002, light1002 ~ light7002
POLL_INTERVAL = 1.5


def read_token_file(path):
    """从 ha_token.txt 中挑出 HA 长期访问令牌（JWT 以 eyJ 开头），忽略说明文字。"""
    if not os.path.exists(path):
        return ""
    with open(path, "r", encoding="utf-8-sig", errors="replace") as f:
        lines = [ln.strip() for ln in f.read().splitlines()]
    candidates = [
        ln for ln in lines
        if len(ln) >= 30 and (ln.startswith("eyJ") or all(c.isalnum() or c in "._-=" for c in ln))
    ]
    return max(candidates, key=len) if candidates else ""


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def ha_api(path, method="GET", payload=None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(
        HA_URL + path,
        data=data,
        method=method,
        headers={
            "Authorization": "Bearer " + HA_TOKEN,
            "Content-Type": "application/json",
        },
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        body = resp.read().decode("utf-8")
        return json.loads(body) if body else None


def discover_channels():
    """按 friendly_name '灯泡 CHx' 自动找出目标设备的 8 路 light 实体。"""
    states = ha_api("/api/states")
    try:
        devices = {d["id"]: d for d in ha_api("/api/devices")}
    except Exception:
        devices = {}

    groups = {}
    for s in states:
        eid = s["entity_id"]
        if not eid.startswith("light."):
            continue
        fname = s["attributes"].get("friendly_name", "")
        m = re.match(r"^灯泡\s*CH(\d+)$", fname.strip())
        if not m:
            continue
        dev = devices.get(s["attributes"].get("device_id"), {})
        dev_name = dev.get("name_by_user") or dev.get("name") or "(未知设备)"
        ch = int(m.group(1))
        groups.setdefault(dev_name, []).append((ch, eid, dev_name))

    if not groups:
        sys.exit("未在 HA 中找到「灯泡 CH1~CH8」实体，请确认 ThinkHome 集成在线。")

    log("发现以下 8 路灯光设备：")
    for name, items in groups.items():
        log(f"  - {name}: {len(items)} 路")

    target = None
    for name, items in groups.items():
        if DEVICE_HINT.lower() in name.lower():
            target = (name, items)
            break
    if target is None:
        # 退而求其次：选通道数最多的那台
        target = max(groups.items(), key=lambda kv: len(kv[1]))

    name, items = target
    items.sort(key=lambda x: x[0])
    channels = {ch: eid for ch, eid, _ in items}
    log(f"已选定设备：{name}")
    for ch in range(1, 9):
        log(f"  CH{ch} -> {TOPICS[ch - 1]} -> {channels.get(ch, '(缺失)')}")
    return channels


def call_ha(channels, ch, on):
    eid = channels.get(ch)
    if not eid:
        log(f"CH{ch} 不存在，忽略")
        return
    service = "turn_on" if on else "turn_off"
    try:
        ha_api(f"/api/services/light/{service}", "POST", {"entity_id": eid})
        log(f"下发 {eid} -> {'on' if on else 'off'}")
    except urllib.error.HTTPError as e:
        log(f"HA 服务调用失败 {e.code}: {e.read().decode('utf-8', 'replace')}")
    except Exception as e:
        log(f"HA 服务调用异常: {e}")


def main():
    global HA_TOKEN
    if not HA_TOKEN:
        HA_TOKEN = read_token_file(os.path.join(os.path.dirname(os.path.abspath(__file__)), "ha_token.txt"))
    if not HA_TOKEN or not BEMFA_UID:
        sys.exit("请填写 BEMFA_UID，并确保 HA_TOKEN 或 ha_token.txt 可用")

    channels = discover_channels()
    mqtt_client = mqtt.Client(
        client_id=BEMFA_UID,
        callback_api_version=mqtt.CallbackAPIVersion.VERSION1,
    )
    cache = {}

    def on_connect(client, userdata, flags, rc):
        if rc == 0:
            log("已连接巴法云 MQTT")
            for topic in TOPICS:
                client.subscribe(topic + "/set")
            log("已订阅 " + ", ".join(t + "/set" for t in TOPICS))
        else:
            log(f"巴法云连接失败 rc={rc}")

    def on_disconnect(client, userdata, rc):
        log(f"巴法云断开 rc={rc}，将自动重连")

    def on_message(client, userdata, msg):
        topic = msg.topic
        payload = msg.payload.decode("utf-8", "replace").strip().lower()
        if not topic.endswith("/set"):
            return
        base = topic[:-4]
        if base not in TOPICS:
            return
        ch = TOPICS.index(base) + 1
        if payload in ("on", "1", "true", "打开", "开"):
            call_ha(channels, ch, True)
        elif payload in ("off", "0", "false", "关闭", "关"):
            call_ha(channels, ch, False)
        else:
            log(f"忽略未知指令 {topic} = {payload}")

    mqtt_client.on_connect = on_connect
    mqtt_client.on_message = on_message
    mqtt_client.on_disconnect = on_disconnect
    mqtt_client.reconnect_delay_set(min_delay=2, max_delay=30)
    mqtt_client.connect(MQTT_HOST, MQTT_PORT, keepalive=60)
    mqtt_client.loop_start()

    log("开始轮询 HA 状态并同步巴法云（Ctrl+C 退出）")
    try:
        while True:
            try:
                states = ha_api("/api/states")
                by_id = {s["entity_id"]: s["state"] for s in states}
                for ch in range(1, 9):
                    eid = channels.get(ch)
                    if not eid or eid not in by_id:
                        continue
                    state = "on" if by_id[eid] == "on" else "off"
                    if cache.get(ch) != state:
                        cache[ch] = state
                        mqtt_client.publish(TOPICS[ch - 1], state)
                        log(f"状态上报 {TOPICS[ch - 1]} = {state}")
            except Exception as e:
                log(f"轮询 HA 异常: {e}")
            time.sleep(POLL_INTERVAL)
    except KeyboardInterrupt:
        log("已停止")
    finally:
        mqtt_client.loop_stop()
        mqtt_client.disconnect()


if __name__ == "__main__":
    main()
