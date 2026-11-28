#!/bin/sh
# rootfs 内的入口。AgyService 用 proot 调这个。
set -eu
cd /root/gtui || exit 1

# 出口代理：Android 侧 sing-box 在本机 2333
export GEMINI_PROXY="${GEMINI_PROXY:-http://127.0.0.1:2333}"
export SECURE_PROXY="$GEMINI_PROXY"
export GWEB_HOST=0.0.0.0
export GWEB_PORT="${GWEB_PORT:-18960}"

exec python3 -u gweb.py --host "$GWEB_HOST" --port "$GWEB_PORT"
