#!/usr/bin/env bash
# build-rootfs.sh —— 在 x86_64 CI 上产出 aarch64 Debian rootfs.tar.gz
#
# 三层事实：
#   1. debootstrap 第二段要 chroot 跑 arm64 postinst -> 靠 qemu binfmt，容器 CI 里常失败
#   2. debootstrap --foreign 只解 base，--include 的包不装
#   3. 宿主 apt-get update 加了 arm64 架构会因为 Ubuntu 源没有 arm64 索引而 exit 100
#
# 所以走最笨但最稳的办法：**自己读 Packages 索引，手写依赖闭包，逐个 dpkg-deb -x**。
# dpkg-deb 只解压不执行，x86_64 上拆 arm64 deb 完全没问题。
#
# 用法：build-rootfs.sh <输出目录> [minimal|full]
set -euo pipefail

OUT=${1:?usage: build-rootfs.sh <outdir> [minimal|full]}
VARIANT=${2:-minimal}
WORK=$(mktemp -d)
ROOTFS="$OUT/rootfs"
MIRROR=${DEBIAN_MIRROR:-https://deb.debian.org/debian}
SUITE=bookworm

echo "==> 1/5 debootstrap --foreign（拿到可用的 base）"
rm -rf "$ROOTFS"
mkdir -p "$ROOTFS"
sudo debootstrap --foreign --arch=arm64 --variant=minbase \
  "$SUITE" "$ROOTFS" "$MIRROR"
for f in /bin/bash /bin/sh /usr/bin/dpkg; do
  [ -e "$ROOTFS$f" ] || { echo "  MISS $f"; exit 1; }
done
echo "  base ok"

# debootstrap 用 sudo 跑的，文件属 root。后面所有 echo > 文件都要写权限，
# 干脆整棵树交还给当前用户（打包时再用 --owner=0 改回去）。
sudo chown -R "$(id -u):$(id -g)" "$ROOTFS"

echo "==> 2/5 下载 Packages 索引"
for comp in main; do
  curl -fsSL --retry 3 "$MIRROR/dists/$SUITE/$comp/binary-arm64/Packages.xz" -o "$WORK/P-$comp.xz" || \
  curl -fsSL --retry 3 "$MIRROR/dists/$SUITE/$comp/binary-arm64/Packages.gz" -o "$WORK/P-$comp.gz"
done
xz -dc "$WORK/P-main.xz" > "$WORK/Packages" 2>/dev/null || gunzip -c "$WORK/P-main.gz" > "$WORK/Packages"
echo "  $(grep -c "^Package:" "$WORK/Packages") 个包"

echo "==> 3/5 手写依赖闭包 + 逐个解包"
export WORK ROOTFS MIRROR
python3 - "$VARIANT" <<'PY'
import os, re, subprocess, sys

work = os.environ["WORK"]
rootfs = os.environ["ROOTFS"]
mirror = os.environ["MIRROR"]
variant = sys.argv[1]

# 解析 Packages 索引：包名 -> (Filename, Depends, Pre-Depends)
pkgs = {}
cur = {}
for line in open(os.path.join(work, "Packages"), encoding="utf-8", errors="replace"):
    line = line.rstrip("\n")
    if not line:
        if cur.get("Package"):
            pkgs[cur["Package"]] = cur
        cur = {}
        continue
    if line[0] in " \t":
        continue
    if ":" in line:
        k, _, v = line.partition(":")
        cur[k.strip()] = v.strip()
if cur.get("Package"):
    pkgs[cur["Package"]] = cur

# 注意 libexpat1：python3.11 的 DT_NEEDED 是 libexpat.so.1，
# 而 libexpatw.so.1 是 **w** 变体（wide char），两者不能互相顶替。
# 之前 want 里没有它，打出来的 rootfs 里 python3 一跑就是
# "error while loading shared libraries: libexpat.so.1"，
# 连带 ofm_gateway_proxy.py 起不来。别删这一项。
# nodejs 必装，即使 minimal 也要：
#   plugins/*/sidecars/* 全部是 `node xxx.mjs` 起的 MCP / 面板守护进程。
#   rootfs 里没有 node 时 LS 日志会刷
#     Sidecar usage-monitor/panel exited with error: exec: "node": executable file not found
#   然后每 60 秒重试一次，面板永远空白——看起来像"插件没装好"，其实只是缺解释器。
want = ["python3", "git", "curl", "ca-certificates", "openssl",
        "libexpat1", "libffi8", "zlib1g", "libssl3",
        "procps", "less", "unzip", "wget", "jq", "nodejs"]
if variant == "full":
    want += ["build-essential", "clang", "lld", "cmake", "pkg-config",
             "libssl-dev", "rustc", "cargo", "npm"]

def parse_dep(s):
    """从 "a (>= 1), b | c, d:any" 里取候选包名列表的列表"""
    out = []
    if not s:
        return out
    for group in s.split(","):
        group = group.strip()
        if not group:
            continue
        alts = []
        for alt in group.split("|"):
            alt = alt.strip().split("(")[0].strip()
            alt = alt.split(":")[0].strip()
            if alt and re.fullmatch(r"[a-z0-9][a-z0-9+.-]*", alt):
                alts.append(alt)
        if alts:
            out.append(alts)
    return out

seen = set()
order = []
def resolve(name, depth=0):
    if name in seen or depth > 40:
        return
    seen.add(name)
    meta = pkgs.get(name)
    if not meta:
        return
    # 先递归依赖，再放自己（安装顺序）
    for key in ("Pre-Depends", "Depends"):
        for alts in parse_dep(meta.get(key, "")):
            # 选第一个在索引里存在的候选
            for cand in alts:
                if cand in pkgs:
                    resolve(cand, depth + 1)
                    break
    order.append(name)

for w in want:
    if w not in pkgs:
        print("  skip %s (not in index)" % w)
        continue
    resolve(w)

print("  闭包 %d 个包" % len(order))
dl = os.path.join(work, "debs")
os.makedirs(dl, exist_ok=True)
env = dict(os.environ)
env["DEBIAN_FRONTEND"] = "noninteractive"
ok = fail = 0
for name in order:
    meta = pkgs[name]
    fn = meta.get("Filename")
    if not fn:
        continue
    base = os.path.basename(fn)
    path = os.path.join(dl, base)
    if not os.path.exists(path):
        r = subprocess.run(["curl", "-fsSL", "--retry", "2", "-o", path,
                            mirror + "/" + fn], capture_output=True)
        if r.returncode != 0:
            print("  warn: download %s failed" % name)
            fail += 1
            continue
    # -x 只解压，不跑 postinst
    r = subprocess.run(["sudo", "dpkg-deb", "-x", path, rootfs],
                       capture_output=True)
    if r.returncode != 0:
        print("  warn: extract %s failed: %s" % (name, r.stderr[:120]))
        fail += 1
    else:
        ok += 1
print("  解包 %d 个，失败 %d 个" % (ok, fail))
PY

echo "==> 4/5 系统文件 + 精简"
# 上面 dpkg-deb -x 是 sudo 跑的，文件又变回 root 拥有；这里再交还一次，
# 否则后面 echo > "$ROOTFS/etc/xxx" 全部 Permission denied。
sudo chown -R "$(id -u):$(id -g)" "$ROOTFS"
if [ ! -s "$ROOTFS/etc/passwd" ]; then
  printf '%s\n' \
    'root:x:0:0:root:/root:/bin/bash' \
    'daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin' \
    'bin:x:2:2:bin:/bin:/usr/sbin/nologin' \
    'sys:x:3:3:sys:/dev:/usr/sbin/nologin' \
    'sync:x:4:65534:sync:/bin:/bin/sync' \
    'nobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin' \
    > "$ROOTFS/etc/passwd"
fi
if [ ! -s "$ROOTFS/etc/group" ]; then
  printf '%s\n' \
    'root:x:0:' 'daemon:x:1:' 'bin:x:2:' 'sys:x:3:' \
    'adm:x:4:' 'tty:x:5:' 'disk:x:6:' 'nogroup:x:65534:' \
    > "$ROOTFS/etc/group"
fi
echo "agy" > "$ROOTFS/etc/hostname"
printf "nameserver 1.1.1.1\nnameserver 8.8.8.8\n" > "$ROOTFS/etc/resolv.conf"
printf "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost\n" > "$ROOTFS/etc/hosts"
rm -f "$ROOTFS/etc/mtab"

rm -rf "$ROOTFS"/var/cache/apt/* \
            "$ROOTFS"/var/lib/apt/lists/* \
            "$ROOTFS"/usr/share/doc/* \
            "$ROOTFS"/usr/share/man/* \
            "$ROOTFS"/usr/share/info/* \
            "$ROOTFS"/usr/share/lintian \
            "$ROOTFS"/tmp/* \
            "$ROOTFS"/var/log/* 2>/dev/null || true
mkdir -p "$ROOTFS/root/agy-ofm" "$ROOTFS/root/.config/antigravity"

echo "--- rootfs 自检 ---"
ls -la "$ROOTFS" | head -25
echo "--- /bin 与 /usr/bin ---"
ls -ld "$ROOTFS/bin" "$ROOTFS/usr/bin" 2>&1
ls "$ROOTFS/bin" 2>/dev/null | head -8
echo "--- 关键文件 ---"
for f in /bin/bash /usr/bin/bash /bin/sh /usr/bin/env /usr/bin/python3 /usr/bin/git; do
  if [ -e "$ROOTFS$f" ]; then echo "  ok   $f"; else echo "  MISS $f"; fi
done

# 关键 so 必须能解析（缺一个，PRoot 里对应程序就是 "error while loading
# shared libraries"，而这条错误不会让 APK 崩，只会静默降级，很难发现）。
# 注意：这一步跑在 usrmerge 合并**之前**，此时 libexpat.so.1 还在
# /lib/aarch64-linux-gnu/（尚未合并进 usr/），所以这里的 MISS 是正常的。
# 真正的硬门禁在合并之后那份检查里。
echo "--- 关键 so（合并前，仅供参考）---"
for so in libc.so.6 ld-linux-aarch64.so.1 libexpat.so.1 libz.so.1 libssl.so.3; do
  if [ -e "$ROOTFS/usr/lib/aarch64-linux-gnu/$so" ] || [ -e "$ROOTFS/lib/aarch64-linux-gnu/$so" ]; then
    echo "  ok   $so"
  else
    echo "  MISS $so"
  fi
done
du -sh "$ROOTFS"

echo "==> 4.5/5 补 usrmerge 链接（关键）"
# Debian bookworm 是 usrmerge 布局：/bin /lib /sbin 本应是指向 usr/ 的软链接。
# 普通安装由 usrmerge 包的 postinst 建这些链接，而 debootstrap --foreign 跳过了
# 第二段（就是那些 postinst），所以 bin/ lib/ sbin/ 只是空壳目录：
#   bin/  只有 kill ps tar 这几个真文件，没有 bash
#   usr/bin/ 有 344 个，包括 bash
# 结果：PRoot 里 exec /bin/bash 直接 ENOENT，AgyService 看到退出码 1。
# 这里手工把它们合并掉：把 bin/ 里独有的文件搬进 usr/bin，再整个替换成软链接。
# 递归合并两棵树。
#
# 为什么必须递归：/lib 下面不是一个平铺目录，而是 /lib/aarch64-linux-gnu/。
# 之前这里只做 maxdepth=1 的浅搬，看到 usr/lib/aarch64-linux-gnu 已存在就
# 把整个 lib/aarch64-linux-gnu **直接丢弃**——于是只在 /lib 里存在的库全没了。
# 实测受害者：libexpat1 的 libexpat.so.1 只装在 ./lib/aarch64-linux-gnu/，
# 浅搬之后消失，python3.11 一跑就
#   "error while loading shared libraries: libexpat.so.1"，
# 连带 ofm_gateway_proxy.py 起不来，网关模式静默失效。
merge_tree() {
  local src=$1   # 旧位置绝对路径
  local dst=$2   # 新位置绝对路径
  local item base
  [ -d "$src" ] || return 0
  mkdir -p "$dst"
  for item in "$src"/* "$src"/.[!.]*; do
    [ -e "$item" ] || [ -L "$item" ] || continue
    base=$(basename "$item")
    if [ -d "$item" ] && [ ! -L "$item" ] && [ -d "$dst/$base" ] && [ ! -L "$dst/$base" ]; then
      # 两边都是真目录 -> 继续往下合
      merge_tree "$item" "$dst/$base"
    elif [ -e "$dst/$base" ] || [ -L "$dst/$base" ]; then
      # usr 侧已有同名 -> usr 优先，丢掉旧的那份
      rm -rf "$item"
    else
      mv "$item" "$dst/$base"
    fi
  done
}

merge_dir() {
  local d=$1
  local target="usr/$d"
  [ -e "$ROOTFS/$d" ] || return 0
  # 已经是软链接就不用管（某些镜像已经合并过）
  if [ -L "$ROOTFS/$d" ]; then
    echo "  $d 已是软链接，跳过"
    return 0
  fi
  [ -d "$ROOTFS/$d" ] || return 0
  mkdir -p "$ROOTFS/$target"
  merge_tree "$ROOTFS/$d" "$ROOTFS/$target"
  rm -rf "$ROOTFS/$d"
  ln -s "$target" "$ROOTFS/$d"
  echo "  $d -> $target"
}

for d in bin sbin lib lib64; do
  merge_dir "$d"
done

# 自检：这三个必须能通过软链接访问到
for f in /bin/bash /bin/sh /usr/bin/env; do
  if [ -e "$ROOTFS$f" ]; then echo "  ok   $f"; else echo "  FAIL $f（usrmerge 未生效）"; exit 1; fi
done

# 合并之后再查一次关键 so。
# 上面那次检查跑在合并之前，而 libexpat.so.1 原本装在 /lib/aarch64-linux-gnu/，
# 所以那时必然 MISS——真正要看的是合并之后它在不在 usr/lib/aarch64-linux-gnu/。
echo "--- 关键 so（合并后）---"
missing_so=0
for so in libc.so.6 ld-linux-aarch64.so.1 libexpat.so.1 libz.so.1 libssl.so.3; do
  if [ -e "$ROOTFS/usr/lib/aarch64-linux-gnu/$so" ]; then
    echo "  ok   $so"
  else
    echo "  MISS $so"
    missing_so=1
  fi
done
[ "$missing_so" = 0 ] || { echo "FATAL: 合并后仍缺关键共享库"; exit 1; }

echo "==> 4.9/5 生成 CA 证书束（关键）"
# ca-certificates 的 .crt 是通过 postinst 里的 update-ca-certificates 拼成
# /etc/ssl/certs/ca-certificates.crt 的，并顺带建 hash 符号链接。
# 而我们全程用 dpkg-deb -x，postinst 一个字都没跑 —— 于是包里
# /usr/share/ca-certificates/mozilla/ 有 150 个 .crt，但
# /etc/ssl/certs/ca-certificates.crt 根本不存在。
#
# 后果非常隐蔽：python3 / curl / openssl 自己会搜 capath，能连；但
# language_server 是 Go 写的，Go 的 crypto/x509 只读
# /etc/ssl/certs/ca-certificates.crt 这一个文件，找不到就退回内置根集，
# 而内置根集里没有 GTS Root R1（gstatic.com 的签发者），于是：
#   SearchMarketplace / GetMarketplaceFeatured ->
#   tls: failed to verify certificate: x509: certificate signed by unknown authority
# 表现就是插件市场永远空白。
CA_MOZ="$ROOTFS/usr/share/ca-certificates/mozilla"
CA_OUT="$ROOTFS/etc/ssl/certs"
mkdir -p "$CA_OUT"
if ls "$CA_MOZ"/*.crt >/dev/null 2>&1; then
  cat "$CA_MOZ"/*.crt > "$CA_OUT/ca-certificates.crt"
  # hash 链接：openssl 的 capath 查找要用，python/curl 会走这条路
  for c in "$CA_MOZ"/*.crt; do
    h=$(openssl x509 -hash -noout -in "$c" 2>/dev/null || true)
    [ -n "$h" ] && ln -sf "$(basename "$c")" "$CA_OUT/$h.0" 2>/dev/null || true
  done
  n=$(grep -c 'BEGIN CERTIFICATE' "$CA_OUT/ca-certificates.crt" || echo 0)
  echo "  ca-certificates.crt: $n 张"
  [ "$n" -ge 100 ] || { echo "FATAL: CA 束只有 $n 张，Go 侧 TLS 会全挂"; exit 1; }
else
  echo "FATAL: 没有 $CA_MOZ/*.crt（ca-certificates 没装进来）"
  exit 1
fi

echo "==> 5/5 打包"
cd "$OUT"
tar --owner=0 --group=0 --numeric-owner -czf rootfs.tar.gz -C rootfs .
ls -lh rootfs.tar.gz
rm -rf "$WORK"
echo "DONE"
