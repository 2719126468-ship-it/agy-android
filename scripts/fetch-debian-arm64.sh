#!/usr/bin/env bash
# fetch-debian-arm64.sh —— 从 Docker Registry 拉 Debian arm64 根文件系统
#
# 为什么不用 debootstrap / cloud 镜像：
#   debootstrap 第二段要 chroot 进去跑 apt，在容器化 CI 里 binfmt 注册常失败；
#   Debian cloud 镜像的 tar 布局和预期不一致（没有 /bin/bash 在顶层）。
#
# Docker 镜像的每一层就是一个 tar，按顺序解到一个目录 = 完整 rootfs。
# 全程只做 HTTP GET + tar 解包，不执行任何 aarch64 二进制。
#
# 用法：fetch-debian-arm64.sh <dest-dir> [tag]
set -euo pipefail

DEST=${1:?usage: fetch-debian-arm64.sh <dest-dir> [tag]}
TAG=${2:-bookworm}
REPO=library/debian

auth=$(curl -fsSL "https://auth.docker.io/token?service=registry.docker.io&scope=repository:${REPO}:pull")
tok=$(printf "%s" "$auth" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')
[ -n "$tok" ] || { echo "no docker token" >&2; exit 1; }

ACC="application/vnd.docker.distribution.manifest.list.v2+json,application/vnd.oci.image.index.v1+json,application/vnd.docker.distribution.manifest.v2+json,application/vnd.oci.image.manifest.v1+json"

# 1) 拿 index，选 arm64
idx=$(curl -fsSL -H "Authorization: Bearer $tok" -H "Accept: $ACC" \
      "https://registry-1.docker.io/v2/${REPO}/manifests/${TAG}")
digest=$(printf "%s" "$idx" | python3 -c '\
import json,sys
d=json.load(sys.stdin)
ms=d.get("manifests") or []
for m in ms:
    p=m.get("platform") or {}
    if p.get("architecture")=="arm64" and p.get("os")=="linux":
        print(m["digest"]); break
')
[ -n "$digest" ] || { echo "no arm64 manifest in index" >&2; printf "%s" "$idx" | head -c 400 >&2; exit 1; }
echo "arm64 manifest: $digest"

# 2) 拿 arm64 manifest，列出 layers
man=$(curl -fsSL -H "Authorization: Bearer $tok" -H "Accept: $ACC" \
      "https://registry-1.docker.io/v2/${REPO}/manifests/${digest}")
printf "%s" "$man" | python3 -c '\
import json,sys
d=json.load(sys.stdin)
for l in d.get("layers", []):
    print(l["digest"])
' > /tmp/layers.txt
echo "layers: $(wc -l < /tmp/layers.txt)"

mkdir -p "$DEST"
n=0
while read -r layer; do
  n=$((n+1))
  echo "  [$n] $layer"
  curl -fsSL -H "Authorization: Bearer $tok" \
    "https://registry-1.docker.io/v2/${REPO}/blobs/${layer}" \
    -o /tmp/layer.tgz
  # docker layer 是 gzip tar；whiteout 文件（.wh.）表示删除，这里忽略即可
  tar -xzf /tmp/layer.tgz -C "$DEST" --numeric-owner --exclude=".wh.*" 2>/dev/null || \
    tar -xzf /tmp/layer.tgz -C "$DEST" --numeric-owner --exclude=".wh.*"
done < /tmp/layers.txt
rm -f /tmp/layer.tgz /tmp/layers.txt

echo "rootfs at $DEST"
du -sh "$DEST"
