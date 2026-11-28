#!/usr/bin/env python3
"""清掉 language_server 留下的死端口发现文件。

LS 正常退出会删 hub_<port>.json，但被 kill -9 或宿主机重启时会残留。
残留文件让 agy-ofm.sh url 去连一个没人监听的端口，报 Connection refused。

用法：prune-discovery.py <rootfs-dir>
"""
import glob
import json
import os
import socket
import sys


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: prune-discovery.py <rootfs-dir>", file=sys.stderr)
        return 2
    daemon = os.path.join(
        sys.argv[1], "root/.gemini/antigravity/daemon")
    removed = 0
    for f in glob.glob(os.path.join(daemon, "hub_*.json")):
        try:
            d = json.load(open(f))
            port = int(d.get("httpPort") or 0)
        except Exception:
            os.remove(f)
            removed += 1
            continue
        s = socket.socket()
        s.settimeout(0.4)
        alive = port and s.connect_ex(("127.0.0.1", port)) == 0
        s.close()
        if not alive:
            os.remove(f)
            print("  prune 死端口 %s" % port)
            removed += 1
    if removed:
        print("  清掉 %d 个陈旧发现文件" % removed)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
