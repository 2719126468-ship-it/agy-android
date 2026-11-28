#!/data/data/com.termux/files/usr/bin/bash
set -u
URL=https://github.com/2719126468-ship-it/agy-android/releases/download/agy-2.36.0-5596661662220288-r20/app-release.apk
cd /sdcard/Download
pkill -f "aria2c.*agy-r20" 2>/dev/null
sleep 1
exec aria2c --enable-rpc=false -x16 -s16 -k4M --continue=true \
  --max-tries=0 --retry-wait=2 --timeout=30 --connect-timeout=15 \
  --console-log-level=warn --summary-interval=20 --allow-overwrite=true \
  -d /sdcard/Download -o agy-r20.apk "$URL"
