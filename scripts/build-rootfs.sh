#!/usr/bin/env bash
# build-rootfs.sh —— 在 x86_64 CI 上产出 aarch64 Debian rootfs.tar.gz
#
# 关键：用 debootstrap --foreign
#   debootstrap 分两段：
#     第一段：下载所有 .deb 并 unpack 到目录 —— 纯文件操作，x86_64 上完全能做
#     第二段：chroot 进去跑每个包的 postinst —— 要 qemu binfmt，容器化 CI 里常失败
#
#   之前一直挂就是因为跑完整 debootstrap，卡在第二段 "Configuring libX..."，
#   日志里只有一个 exit 1，看不出原因。
#
#   --foreign 只做第一段。我们不需要 apt 可用、不需要服务能启动，
#   只需要 /bin/bash、/usr/bin/python3 这些文件存在并被 PRoot 拉起来 ——
#   第一段解包完就有了。后续缺什么用 dpkg-deb -x 补（同样不执行 guest 代码）。
#
# 用法：build-rootfs.sh <输出目录> [minimal|full]
set -euo pipefail

OUT=${1:?usage: build-rootfs.sh <outdir> [minimal|full]}
VARIANT=${2:-minimal}
WORK=$(mktemp -d)
ROOTFS="$OUT/rootfs"
MIRROR=${DEBIAN_MIRROR:-https://deb.debian.org/debian}

echo "==> 1/6 debootstrap --foreign（只解包，不 chroot）"
rm -rf "$ROOTFS"
mkdir -p "$ROOTFS"

# agent 要用的：bash/python3/git/curl/rg/jq；full 再加编译链
INC=ca-certificates,curl,git,python3,openssl,procps,less,unzip,wget,jq,ripgrep
if [ "$VARIANT" = "full" ]; then
  INC="$INC,build-essential,clang,lld,cmake,pkg-config,libssl-dev,rustc,cargo,golang,nodejs,npm"
fi

sudo debootstrap --foreign --arch=arm64 --variant=minbase \
  --include="$INC" \
  bookworm "$ROOTFS" "$MIRROR"

echo "==> 2/6 校验第一段结果"
ok=1
for f in /bin/bash /bin/sh /usr/bin/env /usr/bin/python3; do
  if [ -e "$ROOTFS$f" ]; then echo "  ok   $f"; else echo "  MISS $f"; ok=0; fi
done
if [ "$ok" = "0" ]; then
  echo "first stage did not unpack enough; aborting"
  exit 1
fi

echo "==> 3/6 补齐（dpkg-deb -x，不执行 guest 代码）"
# --foreign 后 dpkg 数据库处于 unpacked 状态，个别包可能没落全，这里兜底
curl -fsSL --retry 3 "$MIRROR/dists/bookworm/main/binary-arm64/Packages.xz" -o "$WORK/Packages.xz" || \
  curl -fsSL --retry 3 "$MIRROR/dists/bookworm/main/binary-arm64/Packages.gz" -o "$WORK/Packages.gz"
if [ -f "$WORK/Packages.xz" ]; then xz -dc "$WORK/Packages.xz" > "$WORK/Packages"; else gunzip -c "$WORK/Packages.gz" > "$WORK/Packages"; fi

pkg_file() {
  awk -v p="$1" 'BEGIN{f=0} $0=="Package: " p {f=1} f && /^Filename:/ {print $2; exit}' "$WORK/Packages"
}
mkdir -p "$WORK/debs"
for name in python3-minimal python3.11-minimal libpython3.11-stdlib; do
  f=$(pkg_file "$name" || true)
  [ -n "${f:-}" ] || { echo "  skip $name"; continue; }
  base=$(basename "$f")
  [ -e "$ROOTFS/usr/lib/python3.11/os.py" ] && [ "$name" = "libpython3.11-stdlib" ] && { echo "  already have $name"; continue; }
  [ -x "$ROOTFS/usr/bin/python3" ] && [ "$name" = "python3-minimal" ] && { echo "  already have $name"; continue; }
  echo "  get  $name"
  curl -fsSL "$MIRROR/$f" -o "$WORK/debs/$base" || { echo "  warn: $name download failed"; continue; }
  dpkg-deb -x "$WORK/debs/$base" "$ROOTFS"
done

echo "==> 4/6 系统文件（第一段不跑 postinst，这些要手写）"
# 没有 second stage，base-passwd 的 postinst 没跑过，用户组可能不完整
if [ ! -s "$ROOTFS/etc/passwd" ]; then
  cat > "$ROOTFS/etc/passwd" <<'PW'
root:x:0:0:root:/root:/bin/bash
daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin
bin:x:2:2:bin:/bin:/usr/sbin/nologin
sys:x:3:3:sys:/dev:/usr/sbin/nologin
sync:x:4:65534:sync:/bin:/bin/sync
nobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin
PW
fi
[ -s "$ROOTFS/etc/group" ] || printf "root:x:0:\ndaemon:x:1:\nbin:x:2:\nsys:x:3:\nadm:x:4:\ntty:x:5:\ndisk:x:6:\nnogroup:x:65534:\n" > "$ROOTFS/etc/group"
[ -s "$ROOTFS/etc/hostname" ] || echo "agy" > "$ROOTFS/etc/hostname"

# DNS / hosts：PRoot 不接管网络，直接用宿主的写法
printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > "$ROOTFS/etc/resolv.conf"
printf "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost\n" > "$ROOTFS/etc/hosts"
rm -f "$ROOTFS/etc/mtab"

# ld.so.cache：正常由 libc6 postinst 生成，这里没有就跳过（ld.so 会走默认路径）
if [ ! -f "$ROOTFS/etc/ld.so.cache" ]; then
  echo "  note: no ld.so.cache, ld.so will use default search paths"
fi

echo "==> 5/6 精简"
rm -rf "$ROOTFS"/var/cache/apt/* \
       "$ROOTFS"/var/lib/apt/lists/* \
       "$ROOTFS"/usr/share/doc/* \
       "$ROOTFS"/usr/share/man/* \
       "$ROOTFS"/usr/share/info/* \
       "$ROOTFS"/usr/share/lintian \
       "$ROOTFS"/tmp/* \
       "$ROOTFS"/var/log/* \
       "$ROOTFS"/usr/share/perl/*/pod \
       "$ROOTFS"/debootstrap 2>/dev/null || true
# debootstrap 的 second-stage 脚本对标"还是需要的"，但 200KB 无所谓，留着
mkdir -p "$ROOTFS/root/agy-ofm" "$ROOTFS/root/.config/antigravity"

echo "--- 最终自检 ---"
for f in /bin/bash /usr/bin/python3 /usr/bin/env; do
  [ -e "$ROOTFS$f" ] && echo "  ok   $f" || { echo "  FAIL $f"; exit 1; }
done
[ -x "$ROOTFS/usr/bin/git" ] && echo "  ok   git" || echo "  warn: no git"
du -sh "$ROOTFS"

echo "==> 6/6 打包"
cd "$OUT"
sudo tar -czf rootfs.tar.gz -C rootfs .
sudo chown "$(id -u):$(id -g)" rootfs.tar.gz
ls -lh rootfs.tar.gz
rm -rf "$WORK"
echo "DONE"
