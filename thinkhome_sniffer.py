#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
ThinkHome 老款 P 系列八路主机 —— 本地 TCP 抓包助手

用途：
  把 USR-WIFI232-A2 配置页里的「远程服务器地址」改成运行本脚本的电脑 IP，
  端口保持 4196，模块就会把 STM32 的 9600/8N1 串口数据透传到本机。
  本脚本监听 TCP 4196，按帧打印十六进制，并保存到 thinkhome_capture.log。

用法：
  python thinkhome_sniffer.py                 # 只读抓包（推荐先用这个）
  python thinkhome_sniffer.py --port 4196
  python thinkhome_sniffer.py --interactive   # 允许从键盘输入 HEX 下发测试帧（谨慎，接 220V）

操作前请确认已备份原配置：p-series.thinkhome.com.cn / 4196 / 9600 8N1。
"""

import argparse
import os
import socket
import sys
import threading
import time
from datetime import datetime

LOG_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "thinkhome_capture.log")
GAP = 0.04  # 串口透传一帧通常连续到达，间隔 40ms 视为一帧结束


def ts():
    return datetime.now().strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]


def log_line(text):
    print(text, flush=True)
    with open(LOG_FILE, "a", encoding="utf-8") as f:
        f.write(text + "\n")


def fmt_frame(data):
    hx = " ".join(f"{b:02X}" for b in data)
    asc = "".join(chr(b) if 32 <= b < 127 else "." for b in data)
    extra = f"  |{asc}|" if len(data) <= 128 else ""
    return f"{hx}{extra}"


def local_ips():
    ips = []
    try:
        host = socket.gethostname()
        for info in socket.getaddrinfo(host, None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except Exception:
        pass
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        if ip not in ips:
            ips.insert(0, ip)
    except Exception:
        pass
    finally:
        s.close()
    return ips or ["<无法自动获取，请 ipconfig 查看>"]


class Hub:
    def __init__(self, interactive=False):
        self.lock = threading.Lock()
        self.client = None
        self.addr = None
        self.interactive = interactive

    def set_client(self, conn, addr):
        with self.lock:
            self.client = conn
            self.addr = addr

    def clear_client(self, conn):
        with self.lock:
            if self.client is conn:
                self.client = None
                self.addr = None

    def send_hex(self, hex_str):
        raw = bytes.fromhex(hex_str.replace(" ", "").replace(",", ""))
        with self.lock:
            conn = self.client
            addr = self.addr
        if not conn:
            log_line(f"[{ts()}] [WARN] 当前没有已连接的 WiFi 模块，无法下发")
            return
        try:
            conn.sendall(raw)
            log_line(f"[{ts()}] [SEND {addr[0]}] {len(raw)}B: {fmt_frame(raw)}")
        except Exception as e:
            log_line(f"[{ts()}] [SEND ERR] {e}")


def handle_client(conn, addr, hub):
    hub.set_client(conn, addr)
    log_line(f"[{ts()}] [CONNECT] {addr[0]}:{addr[1]} —— WiFi 模块已连入")
    buf = bytearray()
    last = time.time()
    conn.settimeout(0.5)
    try:
        while True:
            try:
                chunk = conn.recv(4096)
            except socket.timeout:
                chunk = b""
            now = time.time()
            if chunk:
                buf.extend(chunk)
                last = now
            if buf and (not chunk or now - last >= GAP):
                frame = bytes(buf)
                buf.clear()
                log_line(f"[{ts()}] [RECV {addr[0]}] {len(frame)}B: {fmt_frame(frame)}")
            if not chunk:
                if time.time() - last > 2.0:
                    break
    except (ConnectionResetError, BrokenPipeError, OSError) as e:
        log_line(f"[{ts()}] [DISCONNECT] {addr[0]} ({e})")
    finally:
        if buf:
            log_line(f"[{ts()}] [RECV {addr[0]}] {len(buf)}B: {fmt_frame(bytes(buf))}")
        hub.clear_client(conn)
        try:
            conn.close()
        except Exception:
            pass


def stdin_reader(hub):
    print("交互模式：输入十六进制帧后回车即可下发（例如 FE 11 01 00），输入 quit 退出发送线程。", flush=True)
    for line in sys.stdin:
        line = line.strip()
        if line.lower() in ("quit", "exit"):
            break
        if not line:
            continue
        try:
            hub.send_hex(line)
        except ValueError:
            print("十六进制格式错误，例如：FE 11 01 00", flush=True)


def main():
    ap = argparse.ArgumentParser(description="ThinkHome P-series local TCP sniffer")
    ap.add_argument("--port", type=int, default=4196, help="监听端口，默认 4196")
    ap.add_argument("--interactive", action="store_true", help="允许从键盘下发测试帧（默认只读）")
    args = ap.parse_args()

    print("=" * 72)
    print("ThinkHome 老八路主机 本地 TCP 抓包助手")
    print("=" * 72)
    print("本机可用 IP（填到 WiFi 模块配置页的「远程服务器地址」）：")
    for ip in local_ips():
        print(f"    >>> {ip}")
    print(f"监听端口：TCP {args.port}   串口参数须保持 9600 / 8 / None / 1")
    print(f"日志文件：{LOG_FILE}")
    print("提示：改完模块配置后点确定，模块会重启并自动连上来；然后按墙开/模块按键观察帧。")
    print("=" * 72, flush=True)

    hub = Hub(interactive=args.interactive)
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", args.port))
    srv.listen(8)
    if args.interactive:
        threading.Thread(target=stdin_reader, args=(hub,), daemon=True).start()

    try:
        while True:
            conn, addr = srv.accept()
            threading.Thread(target=handle_client, args=(conn, addr, hub), daemon=True).start()
    except KeyboardInterrupt:
        print("\n已停止。", flush=True)
    finally:
        srv.close()


if __name__ == "__main__":
    main()
