#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ThinkHome P8S/P9S 零硬件改动直连巴法云桥接（完全不依赖 Home Assistant）。

原理：P8S(192.168.x.x) / P9S(192.168.x.x) 的 USR-WIFI232 模块本身就开着
本地 TCP Server 3030，采用 5A-A5 协议。本程序直接连 3030 完成握手、发现、
心跳与 8 路开关控制，另一侧用 MQTT 连巴法云 bemfa.com:9501，实现：
    巴法云 App / 小爱 / 小度  <-->  本程序  <-->  ThinkHome 网关 3030
不刷 STM32、不拆机、不飞线、不改设备网页配置、不需要 HA 运行。

用法：
    python thinkhome_standalone_bemfa.py --list        # 只连网关，列出发现的终端与通道
    python thinkhome_standalone_bemfa.py               # 启动双向桥接（读 bemfa_uid.txt）
    python thinkhome_standalone_bemfa.py --uid 你的私钥UID --host 192.168.x.x
    python thinkhome_standalone_bemfa.py --tid 0123456789ABCDEF   # 指定只映射某一台终端

依赖：仅 Python 3.10+ 标准库 + 同目录 thinkhome_proto/（从开源项目
yiios/ha-thinkhome-local 提取，MIT 协议，无任何 HA 依赖）。
"""

from __future__ import annotations

import argparse
import asyncio
import os
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from thinkhome_proto.client import P9SClient  # noqa: E402

# ---------------------------------------------------------------------------
# 配置区
# ---------------------------------------------------------------------------
DEFAULT_GATEWAY_HOST = "192.168.x.x"   # P8S；P9S 改为 192.168.x.x
GATEWAY_PORT = 3030
BEMFA_HOST = "bemfa.com"
BEMFA_PORT = 9501                        # 非 TLS MQTT；TLS 用 9503（本脚本未启用）

# 巴法云灯具主题：品类由后三位 002 识别，共 8 路
TOPICS = ["light002"] + [f"light{i}002" for i in range(1, 8)]

# 实测默认目标：客厅那台 HW_0x0008 (0D2D) 八路灯控，8 路 CH1..CH8
# 另一台 P8C 灯控 43 (1A1) 的 TID 是 081BE101181111A1，如需改控它把这里替换即可
DEFAULT_TID = "081AE101181102D7"

# 手工固定映射（留空时按 --tid 自动分配；格式：{"light002": ("TID16进制", 1), ...}）
MANUAL_MAP: dict[str, tuple[str, int]] = {}


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def read_uid_file(path: str) -> str:
    """从 bemfa_uid.txt 读取私钥 UID，自动跳过说明文字行。"""
    if not os.path.exists(path):
        return ""
    raw = open(path, "r", encoding="utf-8-sig", errors="ignore").read()
    lines = [ln.strip() for ln in raw.splitlines() if ln.strip()]
    # UID 通常是较长字母数字串；找不到就取最后一行
    for ln in lines:
        if ln.isalnum() and len(ln) >= 16 and not ln.lower().startswith(("http", "bemfa")):
            return ln
    return lines[-1] if lines else ""


# ---------------------------------------------------------------------------
# 极简 MQTT 3.1.1 客户端（QoS0，巴法云直接使用，零第三方依赖）
# ---------------------------------------------------------------------------
def _enc_remaining(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        out.append(b | (0x80 if n else 0))
        if not n:
            return bytes(out)


async def _read_exact(reader: asyncio.StreamReader, n: int) -> bytes:
    data = await reader.readexactly(n)
    return data


async def _read_packet(reader: asyncio.StreamReader) -> tuple[int, bytes]:
    first = await _read_exact(reader, 1)
    ptype = first[0] >> 4
    mult, value = 1, 0
    while True:
        b = (await _read_exact(reader, 1))[0]
        value += (b & 0x7F) * mult
        if not (b & 0x80):
            break
        mult *= 128
        if mult > 128 ** 4:
            raise ValueError("invalid MQTT remaining length")
    return ptype, await _read_exact(reader, value)


class MiniMQTT:
    def __init__(self, host: str, port: int, client_id: str,
                 on_message, keepalive: int = 60):
        self.host = host
        self.port = port
        self.client_id = client_id
        self.on_message = on_message
        self.keepalive = keepalive
        self.writer: asyncio.StreamWriter | None = None
        self._lock = asyncio.Lock()

    async def _send(self, data: bytes) -> None:
        async with self._lock:
            if self.writer is None or self.writer.is_closing():
                return
            self.writer.write(data)
            await self.writer.drain()

    async def publish(self, topic: str, payload: str) -> None:
        body = struct.pack("!H", len(topic.encode())) + topic.encode() + payload.encode()
        await self._send(b"\x30" + _enc_remaining(len(body)) + body)

    async def subscribe(self, topics: list[str]) -> None:
        body = struct.pack("!H", 1)
        for t in topics:
            tb = t.encode()
            body += struct.pack("!H", len(tb)) + tb + b"\x00"
        await self._send(b"\x82" + _enc_remaining(len(body)) + body)

    async def run(self, subscriptions: list[str]) -> None:
        while True:
            try:
                log(f"连接巴法云 {self.host}:{self.port} (client_id={self.client_id[:4]}***)")
                reader, writer = await asyncio.wait_for(
                    asyncio.open_connection(self.host, self.port), timeout=10
                )
                self.writer = writer
                cid = self.client_id.encode()
                payload = (
                    b"\x00\x04MQTT\x04\x02"
                    + struct.pack("!H", self.keepalive)
                    + struct.pack("!H", len(cid))
                    + cid
                )
                await self._send(b"\x10" + _enc_remaining(len(payload)) + payload)
                first, connack = await _read_packet(reader)
                if first != 2 or len(connack) < 2 or connack[1] != 0:
                    raise ConnectionError(f"巴法云 CONNACK 拒绝: {connack.hex()}")
                await self.subscribe(subscriptions)
                log("巴法云已连接，已订阅 8 个 /set 控制主题")
                ping_task = asyncio.create_task(self._ping_loop())
                try:
                    while True:
                        ptype, body = await _read_packet(reader)
                        if ptype == 3:  # PUBLISH
                            tlen = struct.unpack("!H", body[:2])[0]
                            topic = body[2:2 + tlen].decode("utf-8", "ignore")
                            msg = body[2 + tlen:].decode("utf-8", "ignore").strip().lower()
                            self.on_message(topic, msg)
                        elif ptype == 13:  # PINGRESP
                            pass
                finally:
                    ping_task.cancel()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log(f"巴法云连接异常: {type(exc).__name__}: {exc}；3 秒后重连")
            finally:
                if self.writer:
                    self.writer.close()
                    try:
                        await self.writer.wait_closed()
                    except Exception:
                        pass
                    self.writer = None
            await asyncio.sleep(3)

    async def _ping_loop(self) -> None:
        while True:
            await asyncio.sleep(max(10, self.keepalive - 10))
            await self._send(b"\xc0\x00")


# ---------------------------------------------------------------------------
# 桥接核心
# ---------------------------------------------------------------------------
class Bridge:
    def __init__(self, host: str, port: int, uid: str, tid_filter: str | None,
                 list_only: bool, post_ready_wait: float = 6.0):
        self.gw = P9SClient(host, port)
        self.mqtt = MiniMQTT(BEMFA_HOST, BEMFA_PORT, uid, self.on_mqtt_message)
        self.tid_filter = tid_filter.upper().replace(":", "").replace("-", "") if tid_filter else None
        self.list_only = list_only
        self.post_ready_wait = post_ready_wait
        # key=(tid, channel) -> topic；以及反向映射
        self.by_key: dict[tuple[str, int], str] = dict(
            ((tid.upper(), ch), topic) for topic, (tid, ch) in MANUAL_MAP.items()
        )
        self.by_topic: dict[str, tuple[str, int]] = {
            topic: (tid.upper(), ch) for topic, (tid, ch) in MANUAL_MAP.items()
        }
        self.seen: dict[str, set[int]] = {}
        self.gw.add_event_listener(self.on_gw_event)

    def _assign(self, tid: str, channel: int) -> None:
        if self.tid_filter and tid.upper() != self.tid_filter:
            return
        if (tid, channel) in self.by_key:
            return
        # 自动映射：优先把 8 路设备 CH1..CH8 依次分配给 8 个巴法云主题
        used = set(self.by_topic.keys())
        free = [t for t in TOPICS if t not in used]
        if not free:
            return
        topic = free[0]
        self.by_key[(tid, channel)] = topic
        self.by_topic[topic] = (tid, channel)
        log(f"映射  {tid} CH{channel}  <-->  {topic}")

    def on_gw_event(self, ev: dict) -> None:
        kind = ev.get("type")
        if kind == "auth":
            log(f"网关认证成功 coord_id={ev.get('coord_id')}")
        elif kind == "discovered":
            log(f"发现终端 TID={ev.get('tid')} (新={ev.get('is_new')})")
        elif kind == "terminal_info":
            log(f"终端信息 TID={ev.get('tid')} hw={ev.get('hw_type')} "
                f"ver={ev.get('version')} phy={ev.get('physical_num')}")
        elif kind == "switch":
            tid, ch, on = ev["tid"], int(ev["channel"]), bool(ev["on"])
            self.seen.setdefault(tid, set()).add(ch)
            self._assign(tid, ch)
            topic = self.by_key.get((tid, ch))
            if topic and not self.list_only:
                asyncio.create_task(self.mqtt.publish(topic, "on" if on else "off"))
                log(f"网关上报 {tid} CH{ch} -> {topic} = {'on' if on else 'off'}")

    def on_mqtt_message(self, topic: str, msg: str) -> None:
        if not topic.endswith("/set"):
            return
        base = topic[:-4]
        if msg not in ("on", "off"):
            log(f"忽略非 on/off 消息 {topic}={msg!r}")
            return
        target = self.by_topic.get(base)
        if target is None:
            log(f"未映射主题 {base}，当前映射: {list(self.by_topic)}")
            return
        tid, ch = target
        log(f"巴法云控制 {base}={msg} -> {tid} CH{ch}")
        asyncio.create_task(self.gw.async_set_switch(tid, ch, msg == "on"))

    async def run(self) -> None:
        log(f"启动 ThinkHome 网关客户端 {self.gw.host}:{self.gw.port}（零硬件改动模式）")
        await self.gw.start()
        # 等待握手与 RS-485 发现窗口
        wait = 12.0 if self.list_only else 8.0
        deadline = time.monotonic() + wait
        while time.monotonic() < deadline:
            await asyncio.sleep(0.5)
            if self.gw.state.ready:
                break
        if not self.gw.state.ready:
            log("警告：网关尚未 ready，继续等待后台自动重连/发现…")
        else:
            log(f"网关 ready，coord_id={self.gw.state.coord_id}，"
                f"已发现 {len(self.gw.state.discovered_terminals)} 个终端")
        await asyncio.sleep(self.post_ready_wait)
        self._dump_map()
        if self.list_only:
            log("--list 模式结束，未连接巴法云")
            await self.gw.stop()
            return
        await self.mqtt.run([f"{t}/set" for t in TOPICS])

    def _dump_map(self) -> None:
        log("========== 当前 8 路映射 ==========")
        for topic in TOPICS:
            key = self.by_topic.get(topic)
            if key:
                log(f"  {topic:12s} <--> TID={key[0]} CH{key[1]}")
            else:
                log(f"  {topic:12s} <--> (未发现/未映射)")
        if self.seen:
            log("已收到状态上报的终端: " + ", ".join(
                f"{tid}:CH{sorted(chs)}" for tid, chs in self.seen.items()
            ))


def main() -> None:
    ap = argparse.ArgumentParser(description="ThinkHome 3030 <-> 巴法云 MQTT 零硬件改动桥接")
    ap.add_argument("--host", default=DEFAULT_GATEWAY_HOST, help="网关 IP（P8S=192.168.x.x，P9S=192.168.x.x）")
    ap.add_argument("--port", type=int, default=GATEWAY_PORT)
    ap.add_argument("--uid", default="", help="巴法云用户私钥 UID（也可写入 bemfa_uid.txt）")
    ap.add_argument("--tid", default=DEFAULT_TID,
                    help="只映射指定 16 位十六进制 TID 的终端（默认客厅 HW_0x0008 / 0D2D）")
    ap.add_argument("--list", dest="list_only", action="store_true", help="仅扫描网关并打印终端/通道映射，不连巴法云")
    ap.add_argument("--wait", type=float, default=6.0, help="ready 后继续等待发现的秒数（建议 --list 时用 30~40）")
    args = ap.parse_args()

    uid = args.uid or os.environ.get("BEMFA_UID", "") or read_uid_file(
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "bemfa_uid.txt")
    )
    if not args.list_only and not uid:
        sys.exit("请先提供巴法云私钥 UID：--uid <UID> 或在脚本同目录写 bemfa_uid.txt")

    bridge = Bridge(args.host, args.port, uid, args.tid or None, args.list_only, args.wait)
    try:
        asyncio.run(bridge.run())
    except KeyboardInterrupt:
        log("已退出")


if __name__ == "__main__":
    main()
