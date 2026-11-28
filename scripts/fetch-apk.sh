#!/data/data/com.termux/files/usr/bin/bash
# fetch-apk.sh —— 取 agy-android 的发行版 APK。
#
# 为什么单独写：
#   GitHub Release 资产走 objects.githubusercontent.com，在部分出口被限速到
#   几十 KB/s。单线程 gh release download 能卡到几小时。
#
# 这里做三件事：
#   1. 多个候选 URL 依次试（release 资产 / API 重定向 / 镜像前缀）
#   2. aria2c -x16 -s16 分段并发，最后几段限速时自动换连接
#   3. 断点续传：已下部分保留，重跑接着下
#
# 用法：
#   fetch-apk.sh              # 取 latest release
#   fetch-apk.sh <tag>        # 取指定 tag
#   fetch-apk.sh --local      # 直接用项目里已解压的 dist/app-release.apk
set -u

HERE="$(cd "$(dirname "$0")/.." && pwd)"
REPO=${AGY_REPO:-2719126468-ship-it/agy-android}
DEST=${AGY_DEST:-/sdcard/Download}

if [ "${1:-}" = "--local" ]; then
  SRC="$HERE/dist/app-release.apk"
  [ -f "$SRC" ] || { echo "没有 $SRC"; exit 1; }
  cp "$SRC" "$DEST/agy-android-local.apk"
  echo "已复制到 $DEST/agy-android-local.apk"
  ls -lh "$DEST/agy-android-local.apk"
  exit 0
fi

TAG=${1:-}
if [ -z "$TAG" ]; then
  TAG=$(gh release list --repo "$REPO" --limit 1 --json tagName --jq ".[0].tagName" 2>/dev/null)
fi
[ -n "$TAG" ] || { echo "拿不到 release tag，先 gh auth login"; exit 1; }
echo "release: $TAG"

# 资产真实下载地址（API 会 302 到 signed blob URL）
ASSET_URL=$(gh release view "$TAG" --repo "$REPO" --json assets \
            --jq ".assets[0].url" 2>/dev/null)
[ -n "$ASSET_URL" ] || { echo "这个 release 没有资产"; exit 1; }
NAME=$(basename "$ASSET_URL")
OUT="$DEST/$NAME"
mkdir -p "$DEST"

echo "asset: $NAME"
echo "目标: $OUT"
echo

# 候选 1: API 直连（curl 跟随 302，带 token）
# 候选 2: 上面重定向后的 signed URL 交给 aria2c 分段
TOK=$(gh auth token 2>/dev/null)

fetch_with_aria() {
  local url=$1
  aria2c -x16 -s16 -k4M --continue=true \
    --max-tries=0 --retry-wait=3 \
    --timeout=30 --connect-timeout=15 \
    --lowest-speed-limit=20K \
    --console-log-level=warn --summary-interval=20 \
    --allow-overwrite=false --auto-file-renaming=false \
    -d "$DEST" -o "$NAME" "$url"
}

echo "==> 取 signed URL"
SIGNED=$(curl -s -o /dev/null -w "%{redirect_url}" \
  -H "Authorization: token $TOK" \
  -H "Accept: application/octet-stream" \
  "$ASSET_URL")

if [ -n "$SIGNED" ]; then
  echo "==> aria2c 16 线程"
  if fetch_with_aria "$SIGNED"; then
    echo; echo "完成："
    ls -lh "$OUT"
    exit 0
  fi
  echo "aria2c 失败，退回 curl"
fi

echo "==> curl 断点续传"
curl -fL --retry 20 --retry-all-errors --retry-delay 3 \
  --continue-at - --connect-timeout 20 \
  -H "Authorization: token $TOK" \
  -o "$OUT" "$ASSET_URL"

ls -lh "$OUT"
