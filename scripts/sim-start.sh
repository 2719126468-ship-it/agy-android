#!/data/data/com.termux/files/usr/bin/bash
# 模拟 AgyService 的启动方式，验证参数组合
set -u
ROOT=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
NAT=/data/data/com.termux/files/home/agy-android/android/app/src/main/jniLibs/arm64-v8a
CACHE=/data/data/com.termux/files/usr/tmp/agycache
mkdir -p "$CACHE"

echo "=== 用代码里完全相同的参数 ==="
cd "$ROOT"
env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  HOME=/root TERM=xterm-256color LANG=C.UTF-8 \
  PROOT_TMP_DIR="$CACHE" \
  PROOT_L2S_DIR="$ROOT/.l2s" \
  PROOT_NO_SECCOMP=1 \
  LD_LIBRARY_PATH="$NAT" \
  PROOT_LOADER="$NAT/libproot-loader.so" \
  "$NAT/libproot.so" --kill-on-exit --link2symlink --sysvipc -0 --change-id=0:0 \
  --rootfs=. --cwd=/root \
  --bind=/dev --bind=/proc --bind=/sys \
  --bind=/dev/urandom:/dev/random \
  --bind=/storage/emulated/0:/sdcard \
  --bind=/storage/emulated/0:/mnt/sdcard \
  /bin/bash -lc "echo RUN_OK; id -u" 2>&1 | head -12
echo "exit=$?"
