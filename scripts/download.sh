#!/data/data/com.termux/files/usr/bin/bash
set -u
URL=https://github.com/2719126468-ship-it/agy-android/releases/download/agy-2.36.0-5596661662220288-r22/app-release.apk
cd /sdcard/Download
pkill -f "aria2c.*agy-r" 2>/dev/null; sleep 1

# 大文件走代理：aria2c 单连接经 HTTP 代理更稳，多连接经代理容易被掐
exec aria2c --enable-rpc=false \
  --all-proxy="http://127.0.0.1:2333" \
  -x4 -s4 -k4M --continue=true \
  --max-tries=0 --retry-wait=3 --timeout=60 --connect-timeout=25 \
  --lowest-speed-limit=30K \
  --console-log-level=warn --summary-interval=15 --allow-overwrite=true \
  -d /sdcard/Download -o agy-r22.apk "$URL"
