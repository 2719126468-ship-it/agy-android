#!/data/data/com.termux/files/usr/bin/bash
set -u
URL=$(cat /data/data/com.termux/files/usr/tmp/rootfs_url.txt)
cd /sdcard/Download
exec aria2c --enable-rpc=false -x16 -s16 -k4M --continue=true \
  --max-tries=0 --retry-wait=2 --timeout=30 --connect-timeout=15 \
  --console-log-level=warn --summary-interval=20 --allow-overwrite=true \
  -d /sdcard/Download -o rootfs-test.zip "$URL"
