#!/data/data/com.termux/files/usr/bin/bash
# build-local.sh — 在 Termux 本机构建（不依赖 GitHub Actions）
#
# 用途：Actions 排队太久 / 想改一行就试 的时候用。
# 前提：apt install openjdk-17 gradle android-sdk
#
# 注意：这里不构建 rootfs（debootstrap 在 Termux 上跑不动），
# 需要先用 Actions 产出的 rootfs 产物，或者从已有设备拷一份。
set -euo pipefail
W=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$W"

ROOTFS_ASSET="android/app/src/main/assets/rootfs.tar.gz"
if [ ! -f "$ROOTFS_ASSET" ]; then
  echo "缺少 $ROOTFS_ASSET" >&2
  echo "从 Actions 产物下载 rootfs artifact，解压后放到这里：" >&2
  echo "  cp <artifact>/rootfs.tar.gz $ROOTFS_ASSET" >&2
  exit 1
fi

# 把当前 gtui 打进去（比等 Actions 快）
mkdir -p android/app/src/main/assets/web/assets android/app/src/main/assets/gtui
cp gtui/web/index.html gtui/web/app.css gtui/web/app.js android/app/src/main/assets/web/
cp gtui/web/assets/antigravity-cursor.png android/app/src/main/assets/web/assets/
cp gtui/gweb.py gtui/gcore.py gtui/gagent.py gtui/gweb_gemini.py gtui/gemini_tui.py \
   android/app/src/main/assets/gtui/

cd android
chmod +x gradlew || true
./gradlew assembleDebug
echo
echo "APK:"
find . -name '*.apk' -newer build.gradle | head -3
