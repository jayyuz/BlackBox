#!/usr/bin/env python3
"""
XAgent 客户端 —— 通过 adb forward 与 guest 进程内的 agent 通信。

为什么走 adb forward 而不是网络：
    办公网络通常是受限网络，WiFi ADB、局域网互访、出站端口都可能被封。
    adb forward 走 USB 上的 adb daemon，完全不依赖网络。

用法：
    python3 xagent_cli.py forward          # 建立端口转发（一次即可）
    python3 xagent_cli.py ping             # 确认通了
    python3 xagent_cli.py native           # B2: native 方法清单
    python3 xagent_cli.py boundaries       # 已登记的、可触发的方法
    python3 xagent_cli.py watch            # 实时看事件
    python3 xagent_cli.py invoke --id '<id>' --set 0 '你好'
"""

import argparse
import json
import socket
import subprocess
import sys

DEFAULT_PORT = 18777


class Agent:
    def __init__(self, port=DEFAULT_PORT, host="127.0.0.1", timeout=30):
        self.port = port
        self.host = host
        self.timeout = timeout
        self._sock = None
        self._reader = None
        self._next_id = 0

    def connect(self):
        if self._sock:
            return self
        self._sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self._sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self._reader = self._sock.makefile("r", encoding="utf-8", newline="\n")
        return self

    def close(self):
        try:
            if self._reader:
                self._reader.close()
        except Exception:
            pass
        try:
            if self._sock:
                self._sock.close()
        except Exception:
            pass
        self._sock = None
        self._reader = None

    def __enter__(self):
        return self.connect()

    def __exit__(self, *exc):
        self.close()

    def call(self, cmd, **args):
        """发一个指令并等它对应的响应。推送事件会被顺手丢弃。"""
        self.connect()
        self._next_id += 1
        req_id = self._next_id
        payload = json.dumps({"id": req_id, "cmd": cmd, "args": args}, ensure_ascii=False)
        self._sock.sendall(payload.encode("utf-8") + b"\n")

        # 响应可能被 push 事件夹在中间，要一直读到 id 匹配
        for line in self._reader:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except json.JSONDecodeError:
                continue
            if msg.get("id") == req_id:
                return msg
        raise ConnectionError("connection closed before response")

    def watch(self, since=0):
        """持续读推送事件（含历史补发）。生成器，调用方自行中断。"""
        self.connect()
        self._next_id += 1
        self._sock.sendall(json.dumps({
            "id": self._next_id, "cmd": "events",
            "args": {"since": since, "limit": 200},
        }).encode("utf-8") + b"\n")
        for line in self._reader:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except json.JSONDecodeError:
                continue
            if msg.get("push"):
                yield msg.get("event", {})
            elif msg.get("ok") and "data" in msg:
                for item in msg["data"].get("items", []):
                    yield item


# ───────────────────────── adb 辅助 ─────────────────────────

def ensure_forward(port=DEFAULT_PORT):
    """建立 adb forward。重复执行是幂等的。"""
    try:
        subprocess.run(["adb", "forward", f"tcp:{port}", f"tcp:{port}"],
                       check=True, capture_output=True, text=True)
        return True
    except FileNotFoundError:
        print("找不到 adb，请确认它在 PATH 里", file=sys.stderr)
        return False
    except subprocess.CalledProcessError as e:
        print(f"adb forward 失败: {e.stderr}", file=sys.stderr)
        return False


def list_guest_processes():
    """列出设备上正在运行的进程，方便确认目标是否活着。"""
    try:
        out = subprocess.run(["adb", "shell", "ps", "-A", "-o", "PID,NAME"],
                             capture_output=True, text=True, timeout=10).stdout
    except Exception:
        return []
    return [line.split() for line in out.splitlines() if len(line.split()) >= 2]


# ───────────────────────── 输出格式 ─────────────────────────

def pretty(obj):
    return json.dumps(obj, ensure_ascii=False, indent=2)


def fmt_event(e):
    t = e.get("type", "?")
    kind = e.get("kind", "")
    if t == "native_method":
        return f"[B2] {e.get('method')} {e.get('note', '')}"
    if t == "b":
        line = f"[{kind}] {e.get('method')} {e.get('note', '')}"
        if e.get("args"):
            line += f"\n      args: {e['args'][:300]}"
        stack = e.get("stack") or []
        if stack:
            line += "\n      stack:\n" + "\n".join(f"        {f}" for f in stack[:12])
        return line
    if t == "l1":
        url = e.get("url") or e.get("note", "")
        line = f"[L1/{kind}] {url}"
        if e.get("resp"):
            line += f"\n      resp: {e['resp'][:300]}"
        return line
    if t == "invoke":
        return f"[INVOKE] {e.get('method')} -> {e.get('result', '')[:200]}"
    return f"[{t}/{kind}] {json.dumps(e, ensure_ascii=False)[:300]}"


# ───────────────────────── CLI ─────────────────────────

def main():
    ap = argparse.ArgumentParser(description="XAgent client")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    sub = ap.add_subparsers(dest="action", required=True)

    sub.add_parser("forward", help="建立 adb forward")
    for name in ("ping", "info", "native", "boundaries", "ps"):
        sub.add_parser(name)

    p_events = sub.add_parser("events", help="取最近事件")
    p_events.add_argument("--since", type=int, default=0)
    p_events.add_argument("--limit", type=int, default=50)

    p_watch = sub.add_parser("watch", help="持续订阅事件")
    p_watch.add_argument("--since", type=int, default=0)

    p_anchor = sub.add_parser("anchor", help="把一个 Java 方法纳入观测")
    p_anchor.add_argument("--id", required=True)

    p_wrap = sub.add_parser("wrappers", help="找 native 方法的 Java 包装层")
    p_wrap.add_argument("--id", required=True)

    p_invoke = sub.add_parser("invoke", help="触发一次调用")
    p_invoke.add_argument("--id", required=True)
    p_invoke.add_argument("--thread", default="main", choices=["main", "current"],
                          help="投递到哪个线程执行（默认 main，多数方法要求）")
    p_invoke.add_argument("--set", nargs=2, action="append", metavar=("INDEX", "VALUE"),
                          help="覆盖第 N 个参数（可重复）")

    args = ap.parse_args()

    if args.action == "forward":
        sys.exit(0 if ensure_forward(args.port) else 1)

    if args.action == "ps":
        for pid, name in list_guest_processes():
            if "blackbox" in name or ":" in name:
                print(pid, name)
        return

    agent = Agent(port=args.port)
    try:
        if args.action == "ping":
            print(pretty(agent.call("ping")))
        elif args.action == "info":
            print(pretty(agent.call("info")))
        elif args.action == "native":
            r = agent.call("native_methods")
            for item in r["data"]["items"]:
                print(f"[{item['score']:>3}] {item['class']}#{item['name']}{item['sig']}")
            print(f"\n共 {r['data']['count']} 条（按疑似收发排序）")
        elif args.action == "boundaries":
            r = agent.call("boundaries")
            for item in r["data"]["items"]:
                mark = "OK" if item.get("hasTemplate") else "--"
                print(f"[{mark}] {item['id']}")
                if item.get("template"):
                    print(f"        template: {item['template'][:200]}")
            print(f"\n共 {r['data']['count']} 条")
        elif args.action == "events":
            r = agent.call("events", since=args.since, limit=args.limit)
            for item in reversed(r["data"]["items"]):
                print(fmt_event(item))
        elif args.action == "watch":
            print("订阅中，Ctrl-C 退出\n")
            for e in agent.watch(since=args.since):
                print(fmt_event(e))
                sys.stdout.flush()
        elif args.action == "anchor":
            print(pretty(agent.call("anchor", id=args.id)))
        elif args.action == "wrappers":
            r = agent.call("wrappers", id=args.id)
            d = r["data"]
            print(f"native: {d['native']}")
            if d["count"] == 0:
                print(d["hint"])
            for c in d["candidates"]:
                print(f"  {c['id']}")
            print(f"\n{d['hint']}")
        elif args.action == "invoke":
            patch = None
            if args.set:
                indices, values = [], []
                for idx, val in args.set:
                    indices.append(int(idx))
                    if val.lower() in ("true", "false"):
                        values.append(val.lower() == "true")
                    else:
                        try:
                            values.append(int(val))
                        except ValueError:
                            values.append(val)
                patch = {"indices": indices, "values": values}
            print(pretty(agent.call("invoke", id=args.id, patch=patch, thread=args.thread)))
    except (ConnectionRefusedError, ConnectionResetError, socket.timeout, ConnectionError):
        print("连不上 agent。检查：\n"
              "  1. python3 xagent_cli.py forward\n"
              "  2. 目标应用是否在运行\n"
              "  3. config.txt 里 enabled=true 且 packages 含目标包名\n"
              "  4. adb logcat -s XAgent  看模块是否加载",
              file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        pass
    finally:
        agent.close()


if __name__ == "__main__":
    main()
