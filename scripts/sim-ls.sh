#!/data/data/com.termux/files/usr/bin/bash
# 模拟 APK 里的完整启动：rootfs + start.sh + language_server
set -u
DF=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
NAT=/data/data/com.termux/files/home/agy-android/android/app/src/main/jniLibs/arm64-v8a
CACHE=/data/data/com.termux/files/usr/tmp/agycache
mkdir -p "$CACHE"

# 把 language_server 和 start.sh 按 Payload 的方式放进去
mkdir -p "$DF/usr/local/bin" "$DF/root/agy-ofm" "$DF/root/.config/antigravity"
cp /data/data/com.termux/files/usr/tmp/hub/Antigravity-arm64/resources/bin/language_server "$DF/usr/local/bin/" 2>/dev/null || true
ls -lh "$DF/usr/local/bin/language_server"

echo "=== 直接跑 language_server --stamp（最小验证）==="
cd "$DF"
env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root PROOT_TMP_DIR="$CACHE" PROOT_L2S_DIR="$DF/.l2s" \
  LD_LIBRARY_PATH="$NAT" PROOT_LOADER="$NAT/libproot-loader.so" \
  "$NAT/libproot.so" --kill-on-exit --link2symlink -0 --rootfs=. --cwd=/root \
  --bind=/dev --bind=/proc --bind=/sys \
  /usr/local/bin/language_server --stamp 2>&1 | head -8
echo "rc=$?"
