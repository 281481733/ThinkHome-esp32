#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
ThinkHome HA 接口一键自检（纯标准库，无需安装依赖）

自动执行：
  1) GET /api/            验证 HA 地址与长期访问令牌
  2) GET /api/states      统计实体并筛选「灯泡 CH1~CH8」
  3) GET /api/devices     按设备分组列出 ThinkHome 终端
  4) 输出 8 路实体 ID 与当前状态映射（即巴法云桥接将使用的映射）
  5) 可选 --test-ch N     安全试控一路：开 1.5 秒后恢复原状态，验证下发链路

用法：
  python thinkhome_ha_check.py
  python thinkhome_ha_check.py --token 你的令牌
  python thinkhome_ha_check.py --token 你的令牌 --test-ch 1

令牌也可填在下方 HA_TOKEN，或设环境变量 HA_TOKEN。
"""

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime

HA_URL = "http://192.168.x.x:8123"
HA_TOKEN = ""          # 也可在此直接填 HA 长期访问令牌
DEVICE_HINT = "0D2D"
REPORT_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ha_check_report.txt")

LINES = []


def log(msg=""):
    print(msg, flush=True)
    LINES.append(msg)


def api(path, method="GET", payload=None, timeout=10):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(
        HA_URL + path,
        data=data,
        method=method,
        headers={"Authorization": "Bearer " + HA_TOKEN, "Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8")
            return json.loads(body) if body else None
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")
        if e.code == 401:
            raise RuntimeError("401 未授权：HA_TOKEN 无效或已过期，请重新生成长期访问令牌") from e
        if e.code == 404:
            raise RuntimeError(f"404 接口不存在：{path}（检查 HA_URL 是否正确）") from e
        raise RuntimeError(f"HTTP {e.code}：{detail[:300]}") from e
    except urllib.error.URLError as e:
        raise RuntimeError(f"连不上 {HA_URL}：{e.reason}（检查 IP、端口 8123、防火墙、代理）") from e


def discover(states, devices):
    groups = {}
    for s in states:
        eid = s["entity_id"]
        if not eid.startswith("light."):
            continue
        fname = s["attributes"].get("friendly_name", "").strip()
        m = re.match(r"^灯泡\s*CH(\d+)$", fname)
        if not m:
            continue
        dev = devices.get(s["attributes"].get("device_id"), {})
        dev_name = dev.get("name_by_user") or dev.get("name") or "(未知设备)"
        groups.setdefault(dev_name, []).append((int(m.group(1)), eid, s["state"]))
    return groups


def read_token_file(path):
    """从任意文本文件中挑出 HA 长期访问令牌（JWT 以 eyJ 开头），忽略说明文字。"""
    if not os.path.exists(path):
        return ""
    with open(path, "r", encoding="utf-8-sig", errors="replace") as f:
        lines = [ln.strip() for ln in f.read().splitlines()]
    candidates = [
        ln for ln in lines
        if len(ln) >= 30 and (ln.startswith("eyJ") or all(c.isalnum() or c in "._-=" for c in ln))
    ]
    return max(candidates, key=len) if candidates else ""


def main():
    global HA_TOKEN, HA_URL
    ap = argparse.ArgumentParser(description="ThinkHome HA 接口自检")
    ap.add_argument("--url", default=HA_URL, help="HA 地址")
    ap.add_argument("--token", default="", help="HA 长期访问令牌")
    ap.add_argument("--test-ch", type=int, default=0, help="试控指定通道 1-8（会短暂切换后恢复）")
    args = ap.parse_args()
    HA_URL = args.url.rstrip("/")
    token_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ha_token.txt")
    HA_TOKEN = args.token or os.environ.get("HA_TOKEN") or read_token_file(token_file) or HA_TOKEN

    log("=" * 68)
    log("ThinkHome HA 接口自检")
    log(f"时间：{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}")
    log(f"目标：{HA_URL}")
    log("=" * 68)

    if not HA_TOKEN:
        log("[!] 未填 HA_TOKEN。请设置环境变量 HA_TOKEN 或用 --token 传入。")
        log("    获取路径：HA 左下角头像 -> 个人资料 -> 长期访问令牌 -> 创建令牌")
        write_report()
        return 1

    # 1) 连通性与令牌
    try:
        root = api("/api/")
        log(f"[OK] /api/ 连通，HA 版本 {root.get('version', '?')}：{root.get('message', '')}")
    except RuntimeError as e:
        log(f"[FAIL] {e}")
        write_report()
        return 1

    # 2) 实体与设备
    try:
        states = api("/api/states")
        devices = {d["id"]: d for d in api("/api/devices")}
        log(f"[OK] /api/states 返回 {len(states)} 个实体；/api/devices 返回 {len(devices)} 台设备")
    except RuntimeError as e:
        log(f"[FAIL] {e}")
        write_report()
        return 1

    think_devices = [d for d in devices.values() if "thinkhome" in (
        (d.get("name") or "") + (d.get("name_by_user") or "")
    ).lower()]
    log(f"[INFO] ThinkHome 相关设备 {len(think_devices)} 台：")
    for d in think_devices:
        log(f"       - {d.get('name_by_user') or d.get('name')}  (id={d.get('id')})")

    groups = discover(states, devices)
    if not groups:
        log("[FAIL] 未找到「灯泡 CH1~CH8」实体，请确认 ThinkHome Local 集成在线")
        write_report()
        return 1

    log("[INFO] 发现以下 8 路灯光设备：")
    for name, items in groups.items():
        log(f"       - {name}: {len(items)} 路")

    target_name, target_items = None, None
    for name, items in groups.items():
        if DEVICE_HINT.lower() in name.lower():
            target_name, target_items = name, items
            break
    if target_items is None:
        target_name, target_items = max(groups.items(), key=lambda kv: len(kv[1]))
        log(f"[WARN] 未匹配 DEVICE_HINT={DEVICE_HINT}，改用通道最多的设备：{target_name}")

    target_items.sort(key=lambda x: x[0])
    channels = {ch: (eid, state) for ch, eid, state in target_items}
    log("")
    log(f"[OK] 目标设备：{target_name} —— 巴法云桥接将使用以下映射：")
    for ch in range(1, 9):
        eid, state = channels.get(ch, ("(缺失)", "-"))
        log(f"     CH{ch}  light{ch + 1:03d}  {state:4s}  {eid}")

    # 3) 可选试控
    if args.test_ch:
        ch = args.test_ch
        if ch not in channels or channels[ch][0].startswith("("):
            log(f"[FAIL] CH{ch} 不存在，无法试控")
            write_report()
            return 1
        eid, orig = channels[ch]
        orig_on = orig == "on"
        log("")
        log(f"[TEST] 试控 CH{ch} = {eid}，原状态 = {orig}")
        log("       请现场盯住对应照明回路！开 1.5 秒后自动恢复。")
        try:
            api(f"/api/services/light/turn_on", "POST", {"entity_id": eid})
            time.sleep(1.5)
            now = api("/api/states/" + eid)["state"]
            log(f"       下发 turn_on  -> 读到状态 {now}  {'[OK]' if now == 'on' else '[WARN]'}")
            api(f"/api/services/light/turn_off", "POST", {"entity_id": eid})
            time.sleep(0.8)
            final = api("/api/states/" + eid)["state"]
            log(f"       下发 turn_off -> 读到状态 {final}  {'[OK]' if final == 'off' else '[WARN]'}")
            if not orig_on:
                log(f"       已恢复为原状态 off")
            log("[TEST] 下发链路验证完成")
        except RuntimeError as e:
            log(f"[FAIL] 试控出错：{e}")
            write_report()
            return 1

    log("")
    log("[DONE] 自检结束。把这份报告发我即可继续配置巴法云桥接。")
    write_report()
    return 0


def write_report():
    try:
        with open(REPORT_FILE, "w", encoding="utf-8") as f:
            f.write("\n".join(LINES) + "\n")
        print(f"\n报告已保存：{REPORT_FILE}", flush=True)
    except Exception as e:
        print(f"报告保存失败：{e}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
