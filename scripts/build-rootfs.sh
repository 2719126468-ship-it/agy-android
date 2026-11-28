#!/usr/bin/env bash
# build-rootfs.sh —— 在 x86_64 CI 上产出 aarch64 Debian rootfs.tar.gz
#
# 为什么不用普通 debootstrap：
#   它第二段要 chroot 进 arm64 rootfs 跑每个包的 postinst，靠 qemu binfmt。
#   容器化 Runner 里注册常失败，报错只有 "exit code 1"，日志看不出原因。
#
# 为什么 --foreign 还不够：
#   --foreign 到 "Extract" 阶段就停，只解 base 包，--include 列的包不装。
#   所以：先用 --foreign 拿到能用的 bash/dpkg，再自己补依赖。
#
# 补依赖的办法（全程不执行任何 aarch64 二进制）：
#   在 x86_64 宿主上 dpkg --add-architecture arm64 + apt-get download，
#   apt 负责递归解析依赖，下完逐个 dpkg-deb -x 解到 rootfs。
#   postinst 不跑，但 PRoot 场景不需要——我们只要文件在、能 exec。
#
# 用法：build-rootfs.sh <输出目录> [minimal|full]
set -euo pipefail

OUT=${1:?usage: build-rootfs.sh <outdir> [minimal|full]}
VARIANT=${2:-minimal}
WORK=$(mktemp -d)
ROOTFS="$OUT/rootfs"
MIRROR=${DEBIAN_MIRROR:-https://deb.debian.org/debian}

echo "==> 1/6 debootstrap --foreign（只解 base，不 chroot）"
rm -rf "$ROOTFS"
mkdir -p "$ROOTFS"
sudo debootstrap --foreign --arch=arm64 --variant=minbase \
  bookworm "$ROOTFS" "$MIRROR"

echo "==> 2/6 校验 base 解包"
for f in /bin/bash /bin/sh /usr/bin/dpkg; do
  [ -e "$ROOTFS$f" ] || { echo "  MISS $f（debootstrap 没解全）"; exit 1; }
  echo "  ok   $f"
done

echo "==> 3/6 在宿主上解析并下载 arm64 依赖"
sudo dpkg --add-architecture arm64
sudo apt-get update -qq

# agent 真正会用到的；full 再加编译链
WANT="python3 git curl ca-certificates openssl procps less unzip wget jq"
if [ "$VARIANT" = "full" ]; then
  WANT="$WANT build-essential clang lld cmake pkg-config libssl-dev rustc cargo nodejs npm"
fi

# apt-cache depends --recurse 拿全依赖闭包；:arm64 强制 arm64 架构
PKGS=""
for p in $WANT; do
  PKGS="$PKGS $(apt-cache depends --recurse --no-recommends --no-suggests \
          --no-conflicts --no-breaks --no-replaces --no-enhances \
          "${p}:arm64" 2>/dev/null | grep -E "^[a-zA-Z0-9]" | sed "s/$/:arm64/" | sort -u | tr "\n" " ")"
done
PKGS=$(printf "%s\n" $PKGS | sort -u | tr "\n" " ")
echo "  依赖包数量: $(printf "%s\n" $PKGS | wc -l)"

mkdir -p "$WORK/debs"
cd "$WORK/debs"
# apt-get download 会在当前目录放 .deb；单包失败不致命
apt-get download $PKGS 2>&1 | grep -vE "^Get:|^Fetched|^Selecting" | head -20 || true
echo "  下载到 $(ls -1 *.deb 2>/dev/null | wc -l) 个 deb"

echo "==> 4/6 dpkg-deb -x 逐个解包（不执行 postinst）"
n=0
for d in *.deb; do
  [ -e "$d" ] || continue
  dpkg-deb -x "$d" "$ROOTFS" && n=$((n+1)) || echo "  warn: $d extract failed"
done
echo "  解包 $n 个"

echo "==> 5/6 系统文件 + 精简"
# postinst 没跑，这些得手写
[ -s "$ROOTFS/etc/passwd" ] || cat > "$ROOTFS/etc/passwd" <<'PW'
root:x:0:0:root:/root:/bin/bash
daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin
bin:x:2:2:bin:/bin:/usr/sbin/nologin
sys:x:3:3:sys:/dev:/usr/sbin/nologin
sync:x:4:65534:sync:/bin:/bin/sync
nobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin
PW
[ -s "$ROOTFS/etc/group" ] || printf "root:x:0:\ndaemon:x:1:\nbin:x:2:\nsys:x:3:\nadm:x:4:\ntty:x:5:\ndisk:x:6:\nnogroup:x:65534:\n" > "$ROOTFS/etc/group"
echo "agy" > "$ROOTFS/etc/hostname"
printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > "$ROOTFS/etc/resolv.conf"
printf "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost\n" > "$ROOTFS/etc/hosts"
rm -f "$ROOTFS/etc/mtab"

# ld.so.cache 由 libc6 postinst 生成，这里没跑过；补一个空的也行，
# ld.so 找不到 cache 会走默认搜索路径（/lib/aarch64-linux-gnu 等）
sudo mkdir -p "$ROOTFS/etc"

rm -rf "$ROOTFS"/var/cache/apt/* \
       "$ROOTFS"/var/lib/apt/lists/* \
       "$ROOTFS"/usr/share/doc/* \
       "$ROOTFS"/usr/share/man/* \
       "$ROOTFS"/usr/share/info/* \
       "$ROOTFS"/usr/share/lintian \
       "$ROOTFS"/tmp/* \
       "$ROOTFS"/var/log/* 2>/dev/null || true
mkdir -p "$ROOTFS/root/agy-ofm" "$ROOTFS/root/.config/antigravity"

echo "--- 最终自检 ---"
for f in /bin/bash /usr/bin/env /usr/bin/python3; do
  [ -e "$ROOTFS$f" ] && echo "  ok   $f" || { echo "  FAIL $f"; exit 1; }
done
[ -e "$ROOTFS/usr/bin/git" ] && echo "  ok   git" || echo "  warn: no git"
du -sh "$ROOTFS"

echo "==> 6/6 打包"
cd "$OUT"
sudo tar -czf rootfs.tar.gz -C rootfs .
sudo chown "$(id -u):$(id -g)" rootfs.tar.gz
ls -lh rootfs.tar.gz
rm -rf "$WORK"
echo "DONE"
