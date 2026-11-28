#!/usr/bin/env python3
"""构建期补丁：给 gweb.py 加 --host/--port 参数。

原版 gweb.py 从环境变量 GWEB_PORT 读端口、硬编码 0.0.0.0。
APK 里由 AgyService 传命令行参数更明确，避免环境变量被 PRoot 吃掉。
"""
import re
import sys
from pathlib import Path

src = Path(sys.argv[1])
code = src.read_text(encoding="utf-8")

if "--host" in code:
    print("already patched")
    sys.exit(0)

# 在 main() 前插入 argparse
anchor = "async def main() -> None:"
inject = '''def _parse_args():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default=os.environ.get("GWEB_HOST", "0.0.0.0"))
    ap.add_argument("--port", type=int, default=PORT)
    return ap.parse_args()


async def main() -> None:'''

code = code.replace(anchor, inject, 1)

# main() 里用解析出来的值
code = code.replace(
    '    runner = web.AppRunner(app)',
    '    args = _parse_args()\n    runner = web.AppRunner(app)', 1)
code = code.replace(
    'site = web.TCPSite(runner, "0.0.0.0", PORT)',
    'site = web.TCPSite(runner, args.host, args.port)', 1)
code = code.replace(
    'str(PORT)',
    'str(args.port)')

src.write_text(code, encoding="utf-8")
print("patched", src)
