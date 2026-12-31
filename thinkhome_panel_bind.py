#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ThinkHome 总线面板按键绑定独立命令行工具（不依赖 Home Assistant）。

基于 yiios/ha-thinkhome-local 逆向的 5A-A5 协议，直连网关 TCP 3030。
支持 P9S(192.168.x.x) 与 P8S(192.168.x.x)；面板绑定帧在 P9S 固件上验证过，
P8S 老款主机可用 learn 子命令现场试一次。

用法示例：
  # 1) 扫描总线，列出所有终端 TID / hw / phy / 全局通道范围（找出面板 TID）
  python thinkhome_panel_bind.py scan --host 192.168.x.x --wait 35

  # 2) 直接把面板第 3 键单击绑定到新 8 路模块的 CH2
  python thinkhome_panel_bind.py bind --host 192.168.x.x \\
      --panel <面板TID> --key 3 --gesture single \\
      --target-tid <新模块TID> --ch 2

  # 3) 若已知全局通道号，直接指定（不依赖终端发现）
  python thinkhome_panel_bind.py bind --panel <面板TID> --key 3 --global-ch 19

  # 4) 学习模式：网关进入约 30 秒学习状态，现场按一下墙开/面板键即完成绑定
  python thinkhome_panel_bind.py learn --target-tid <新模块TID> --ch 2

  # 5) 解绑某个面板键的单击绑定
  python thinkhome_panel_bind.py unbind --panel <面板TID> --key 3 --gesture single

  # 6) 取消学习模式（仅 P9S）
  python thinkhome_panel_bind.py cancel-learn

安全提示：绑定会写入网关 flash，操作前先记录当前绑定；涉及 220V 强电请断电接线。
"""

from __future__ import annotations

import argparse
import asyncio
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from thinkhome_proto.client import P9SClient  # noqa: E402
from thinkhome_proto.const import (  # noqa: E402
    NAME_TO_PANEL_GESTURE,
    NAME_TO_PANEL_TARGET_TYPE,
    PANEL_HW_TYPES,
)
from thinkhome_proto.protocol import terminal_to_global_ch  # noqa: E402

DEFAULT_HOST = "192.168.x.x"   # P9S；P8S 用 192.168.x.x
DEFAULT_PORT = 3030

HW_LABEL = {
    0x0005: "P8C 8路灯控",
    0x0008: "HW_0x0008 8路灯控",
    0x000B: "P8C 8路灯控",
    0x0013: "K8pro 八键总线面板",
    0x0016: "16键总线面板",
    0x0057: "触摸面板",
    0x0038: "P9S 主机(slot0)",
    0x0084: "P9X-CL 窗帘电机",
}


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def norm_tid(s: str) -> str:
    t = s.upper().replace(":", "").replace("-", "").replace(" ", "")
    if len(t) != 16 or any(c not in "0123456789ABCDEF" for c in t):
        raise ValueError(f"TID 必须是 16 位十六进制，收到: {s!r}")
    return t


def gesture_value(name: str) -> int:
    if name.isdigit():
        v = int(name)
        if v in set(NAME_TO_PANEL_GESTURE.values()) or v == 240:
            return v
        raise ValueError(f"不支持的手势编号: {name}")
    if name not in NAME_TO_PANEL_GESTURE:
        raise ValueError(f"不支持的手势: {name}，可选 {list(NAME_TO_PANEL_GESTURE)}")
    return NAME_TO_PANEL_GESTURE[name]


def target_value(name: str) -> int:
    if name.isdigit():
        v = int(name)
        if v in NAME_TO_PANEL_TARGET_TYPE.values():
            return v
        raise ValueError(f"不支持的目标类型编号: {name}")
    if name not in NAME_TO_PANEL_TARGET_TYPE:
        raise ValueError(
            f"不支持的目标类型: {name}，可选 {list(NAME_TO_PANEL_TARGET_TYPE)}"
        )
    return NAME_TO_PANEL_TARGET_TYPE[name]


def on_event(ev: dict) -> None:
    kind = ev.get("type")
    if kind == "auth":
        log(f"网关认证成功 coord_id={ev.get('coord_id')}")
    elif kind == "panel_key_bind":
        log(f"网关面板绑定事件: {ev}")
    elif kind in ("panel_button_press", "keypad_press"):
        log(f"面板按键事件: {ev}")


async def connect_and_discover(host: str, port: int, wait: float) -> P9SClient:
    gw = P9SClient(host, port)
    gw.add_event_listener(on_event)
    log(f"连接 ThinkHome 网关 {host}:{port} ...")
    await gw.start()
    deadline = time.monotonic() + 20.0
    while time.monotonic() < deadline:
        if gw.state.ready:
            break
        await asyncio.sleep(0.3)
    if not gw.state.ready:
        await gw.stop()
        raise ConnectionError(
            f"无法与 {host}:{port} 完成 5A-A5 认证（请确认网关在线、3030 端口开放、"
            "未被 HA/其他程序占用）"
        )
    log(f"网关 ready，coord_id={gw.state.coord_id}，等待终端发现 {wait:g}s ...")
    await asyncio.sleep(wait)
    return gw


def dump_terminals(gw: P9SClient) -> None:
    terms = gw.state.discovered_terminals
    log(f"========== 总线终端清单（共 {len(terms)} 台）==========")
    for tid, t in terms.items():
        label = HW_LABEL.get(t.hw_type, "未知设备")
        if t.hw_type in PANEL_HW_TYPES:
            label += "  <== 总线面板"
        rng = ""
        if t.hw_type is not None and t.physical_num is not None:
            chs = [terminal_to_global_ch(t.hw_type, t.physical_num, c) for c in range(1, 9)]
            chs = [c for c in chs if c is not None]
            if chs:
                rng = f"  全局通道 {chs[0]}~{chs[-1]}"
        log(f"  TID={tid}  hw=0x{t.hw_type or 0:04X} {label}  "
            f"ver={t.fw_version} phy={t.physical_num}{rng}")
    if gw.state.panel_key_bindings:
        log("客户端已知的面板绑定: " + ", ".join(
            f"{k[0][-4:]}/键{k[1]}/手势{k[2]}" for k in gw.state.panel_key_bindings
        ))
    log("====================================================")


async def do_scan(gw: P9SClient, _args: argparse.Namespace) -> None:
    dump_terminals(gw)


async def do_bind(gw: P9SClient, args: argparse.Namespace) -> None:
    panel = norm_tid(args.panel)
    g = gesture_value(args.gesture)
    tt = target_value(args.target_type)
    target = norm_tid(args.target_tid) if args.target_tid else ""
    if tt == 16 and args.global_ch is None and not target:
        raise ValueError("绑定开关需要 --target-tid + --ch，或直接给 --global-ch")
    if args.global_ch is not None and not (1 <= args.global_ch <= 254):
        raise ValueError("--global-ch 必须在 1..254")
    log(f"下发绑定：面板 {panel} 键{args.key} 手势={args.gesture}({g}) -> "
        f"类型={args.target_type}(0x{tt:02X}) "
        + (f"全局通道 {args.global_ch}" if args.global_ch is not None
           else f"目标 {target} CH{args.ch}"))
    ok = await gw.async_bind_panel_key(
        panel,
        args.key,
        tt,
        target_tid=target,
        channel=args.ch,
        global_ch=args.global_ch,
        route=args.route,
        curtain_action=args.curtain_action,
        scene_id=args.scene_id,
        gesture=g,
        wait_ack=not args.no_wait_ack,
        timeout=args.ack_timeout,
    )
    log("绑定成功" if ok else "已发送，但未在超时内收到网关回执（可用 scan 复核或现场按面板键确认）")


async def do_unbind(gw: P9SClient, args: argparse.Namespace) -> None:
    panel = norm_tid(args.panel)
    g = gesture_value(args.gesture)
    log(f"解绑：面板 {panel} 键{args.key} 手势={args.gesture}({g})")
    ok = await gw.async_unbind_panel_key(
        panel, args.key, gesture=g,
        wait_ack=not args.no_wait_ack, timeout=args.ack_timeout,
    )
    log("解绑成功" if ok else "已发送，但未在超时内收到网关回执")


async def do_learn(gw: P9SClient, args: argparse.Namespace) -> None:
    tt = target_value(args.target_type)
    target = norm_tid(args.target_tid) if args.target_tid else ""
    if tt == 16 and args.global_ch is None and not target:
        raise ValueError("学习模式绑定开关需要 --target-tid + --ch，或直接给 --global-ch")
    log(f"进入按键学习模式（约 30 秒）：类型={args.target_type}(0x{tt:02X}) "
        + (f"全局通道 {args.global_ch}" if args.global_ch is not None
           else f"目标 {target} CH{args.ch}"))
    log("现在请到现场按一下要绑定的总线面板按键（单击/双击/长按对应不同绑定）...")
    ok = await gw.async_start_panel_key_learning(
        tt,
        target_tid=target,
        channel=args.ch,
        route=args.route,
        curtain_action=args.curtain_action,
        scene_id=args.scene_id,
    )
    log("学习模式已启动" if ok else "学习帧已发出（无等待回执）")
    await asyncio.sleep(args.learn_wait)
    log("学习等待结束，请现场测试面板按键是否控制目标回路")


async def do_cancel_learn(gw: P9SClient, args: argparse.Namespace) -> None:
    log("取消面板按键学习模式")
    try:
        ok = await gw.async_cancel_panel_key_learning(
            wait_ack=not args.no_wait_ack, timeout=args.ack_timeout
        )
        log("已取消" if ok else "已发送，但未收到回执")
    except ConnectionError as exc:
        log(f"取消失败：{exc}（该命令仅 P9S 有 slot-0 主机时可用；P8S 可等 30 秒自动超时）")


def add_common(ap: argparse.ArgumentParser) -> None:
    ap.add_argument("--host", default=DEFAULT_HOST, help=f"网关 IP（默认 {DEFAULT_HOST}）")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT, help="网关本地端口（默认 3030）")
    ap.add_argument("--wait", type=float, default=12.0,
                    help="认证后等待终端发现的秒数（完整扫描建议 35）")
    ap.add_argument("--no-wait-ack", action="store_true", help="不等待网关回执")
    ap.add_argument("--ack-timeout", type=float, default=3.0, help="等待回执超时秒数")
    ap.add_argument("--no-dump", action="store_true", help="不打印总线终端清单")


def main() -> None:
    ap = argparse.ArgumentParser(
        description="ThinkHome 总线面板按键绑定工具（直连 3030，无需 HA）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    sub = ap.add_subparsers(dest="cmd", required=True)

    p_scan = sub.add_parser("scan", help="扫描总线终端、hw/phy 与全局通道范围")
    add_common(p_scan)

    p_bind = sub.add_parser("bind", help="直接绑定面板物理按键到目标")
    add_common(p_bind)
    p_bind.add_argument("--panel", required=True, help="总线面板 16 位十六进制 TID")
    p_bind.add_argument("--key", type=int, required=True, help="面板物理键号 1..10")
    p_bind.add_argument("--gesture", default="single",
                        help="single/double/long/quad/release 或数字（默认 single）")
    p_bind.add_argument("--target-type", default="switch",
                        help="switch/curtain/ha_event/local_scene/dimmer/cct（默认 switch）")
    p_bind.add_argument("--target-tid", default="", help="目标 8 路模块 16 位十六进制 TID")
    p_bind.add_argument("--ch", type=int, default=1, help="目标终端内通道 1..8（默认 1）")
    p_bind.add_argument("--global-ch", type=int, default=None,
                        help="直接指定网关全局通道 1..254（优先于 --target-tid/--ch）")
    p_bind.add_argument("--route", type=int, default=1, help="窗帘/调光的 route 参数")
    p_bind.add_argument("--curtain-action", type=int, default=1, help="窗帘动作 1开/2停/3关")
    p_bind.add_argument("--scene-id", type=int, default=1, help="本地场景 ID 1..64")

    p_unbind = sub.add_parser("unbind", help="解绑面板某键某手势")
    add_common(p_unbind)
    p_unbind.add_argument("--panel", required=True, help="总线面板 16 位十六进制 TID")
    p_unbind.add_argument("--key", type=int, required=True, help="面板物理键号 1..10")
    p_unbind.add_argument("--gesture", default="single", help="默认 single")

    p_learn = sub.add_parser("learn", help="发起按键学习模式，现场按面板键完成绑定")
    add_common(p_learn)
    p_learn.add_argument("--target-type", default="switch")
    p_learn.add_argument("--target-tid", default="")
    p_learn.add_argument("--ch", type=int, default=1)
    p_learn.add_argument("--global-ch", type=int, default=None)
    p_learn.add_argument("--route", type=int, default=1)
    p_learn.add_argument("--curtain-action", type=int, default=1)
    p_learn.add_argument("--scene-id", type=int, default=1)
    p_learn.add_argument("--learn-wait", type=float, default=35.0,
                         help="启动后等待现场按键的秒数（默认 35）")

    p_cancel = sub.add_parser("cancel-learn", help="取消学习模式（仅 P9S）")
    add_common(p_cancel)

    args = ap.parse_args()
    if args.cmd in ("bind", "unbind") and not (1 <= args.key <= 10):
        sys.exit("--key 必须在 1..10")

    handlers = {
        "scan": do_scan,
        "bind": do_bind,
        "unbind": do_unbind,
        "learn": do_learn,
        "cancel-learn": do_cancel_learn,
    }

    async def run() -> None:
        gw = await connect_and_discover(args.host, args.port, args.wait)
        try:
            if args.cmd != "scan" and not args.no_dump:
                dump_terminals(gw)
            await handlers[args.cmd](gw, args)
        finally:
            await gw.stop()

    try:
        asyncio.run(run())
    except (ValueError, ConnectionError, OSError) as exc:
        sys.exit(f"错误：{exc}")
    except KeyboardInterrupt:
        log("已退出")


if __name__ == "__main__":
    main()
