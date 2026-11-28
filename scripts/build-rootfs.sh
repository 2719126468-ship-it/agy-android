#!/usr/bin/env bash
# build-rootfs.sh —— 在 x86_64 CI 上产出 aarch64 Debian rootfs.tar.gz
#
# 为什么不用 debootstrap：
#   debootstrap 第二段要 chroot 进 arm64 rootfs 跑 apt，靠 qemu-user-static 的
#   binfmt_misc 注册。GitHub Runner 是容器，注册经常静默失败，
#   表现就是 "Configuring liberror-perl..." 之后 exit 1，日志里没有真正的错误。
#
# 这里的做法完全不执行 guest 二进制：
#   1. 解开 Debian 官方 cloud 镜像（已经是 arm64 rootfs，含 bash/python3）
#   2. 缺什么包就用 dpkg-deb -x 离线抽取——dpkg-deb 只解压不执行，
#      在 x86_64 上拆 arm64 的 deb 完全可以
#   3. 清缓存、打包
#
# 用法：build-rootfs.sh <输出目录> [minimal|full]
set -euo pipefail

OUT=${1:?usage: build-rootfs.sh <outdir> [minimal|full]}
VARIANT=${2:-minimal}
WORK=$(mktemp -d)
ROOTFS="$OUT/rootfs"

echo "==> 1/5 下载 Debian 12 arm64 cloud 镜像"
IMG_URL=https://cdimage.debian.org/cdimage/cloud/bookworm/latest/debian-12-genericcloud-arm64.tar.xz
curl -fL --retry 3 --retry-delay 3 "$IMG_URL" -o "$WORK/base.tar.xz"
ls -lh "$WORK/base.tar.xz"

echo "==> 2/5 展开"
mkdir -p "$ROOTFS"
tar -xJf "$WORK/base.tar.xz" -C "$ROOTFS" --numeric-owner

need() { [ -x "$ROOTFS$1" ] || [ -f "$ROOTFS$1" ]; }
echo "--- 关键文件自检 ---"
for f in /bin/bash /bin/sh /usr/bin/env /usr/bin/python3 /usr/bin/apt-get; do
  if need "$f"; then echo "  ok   $f"; else echo "  MISS $f"; fi
done

echo "==> 3/5 缺失的包用 dpkg-deb 离线抽取（不执行任何 arm64 代码）"
BASE=https://deb.debian.org/debian
IDX_URL="$BASE/dists/bookworm/main/binary-arm64/Packages.xz"
curl -fL --retry 3 "$IDX_URL" -o "$WORK/Packages.xz"
xz -dc "$WORK/Packages.xz" > "$WORK/Packages"

pkg_file() {
  awk -v p="$1" 'BEGIN{f=0} $0=="Package: " p {f=1} f && /^Filename:/ {print $2; exit}' "$WORK/Packages"
}

# 这些是运行时真正需要的：python3 跑网关壳和有的 sidecar，git/curl 给 agent 用
WANT="python3 python3-minimal libpython3.11-minimal libpython3.11-stdlib python3.11-minimal"
if [ "$VARIANT" = "full" ]; then
  WANT="$WANT git curl ca-certificates ripgrep jq unzip wget less build-essential"
fi
mkdir -p "$WORK/debs"
for name in $WANT; do
  f=$(pkg_file "$name") || true
  if [ -z "${f:-}" ]; then echo "  skip $name (not in index)"; continue; fi
  echo "  get  $name <- $f"
  curl -fsSL "$BASE/$f" -o "$WORK/debs/$name.deb" || { echo "  warn: download $name failed"; rm -f "$WORK/debs/$name.deb"; }
done
for d in "$WORK"/debs/*.deb; do
  [ -e "$d" ] || continue
  echo "  unpack $(basename "$d")"
  dpkg-deb -x "$d" "$ROOTFS"
done

echo "==> 4/5 精简"
# cloud 镜像自带的东西，PRoot 里全用不上
rm -rf "$ROOTFS"/usr/lib/cloud-init \
       "$ROOTFS"/etc/cloud \
       "$ROOTFS"/var/lib/cloud \
       "$ROOTFS"/etc/systemd/system/multi-user.target.wants/cloud-* \
       "$ROOTFS"/etc/systemd/system/cloud-* \
       "$ROOTFS"/var/cache/apt/* \
       "$ROOTFS"/var/lib/apt/lists/* \
       "$ROOTFS"/usr/share/doc/* \
       "$ROOTFS"/usr/share/man/* \
       "$ROOTFS"/usr/share/info/* \
       "$ROOTFS"/tmp/* \
       "$ROOTFS"/var/log/* 2>/dev/null || true
# PRoot 下这些设备节点会干扰
rm -f "$ROOTFS"/etc/mtab 2>/dev/null || true
# DNS：PRoot 不接管网络，直接用宿主的
echo "nameserver 8.8.8.8" > "$ROOTFS/etc/resolv.conf"
echo "127.0.0.1 localhost" > "$ROOTFS/etc/hosts"
# 我们的脚本目录
mkdir -p "$ROOTFS/root/agy-ofm" "$ROOTFS/root/.config/antigravity"

echo "--- 最终自检 ---"
for f in /bin/bash /usr/bin/python3; do
  if [ -e "$ROOTFS$f" ]; then echo "  ok   $f"; else echo "  FAIL $f"; exit 1; fi
done
"$ROOTFS/usr/bin/python3" --version 2>/dev/null && echo "  (注意：这里能跑说明 runner 也是 arm64)" || echo "  python3 存在（x86_64 runner 上不能执行，正常）"
du -sh "$ROOTFS"

echo "==> 5/5 打包"
cd "$OUT"
tar -czf rootfs.tar.gz -C rootfs .
ls -lh rootfs.tar.gz
rm -rf "$WORK"
echo "DONE"
