#!/data/data/com.termux/files/usr/bin/bash
# 起 agy language_server 并让它完全脱离。
#
# 两个坑：
#   1. 后台作业结束会向进程组发 SIGTERM，proot 的 vpid 1 会跟着死 -> 必须 setsid
#   2. LS 的 --http_server_port 会被环境里的 LS_HTTP_PORT 覆盖，
#      所以不假定端口，起来后从发现文件找活的那个
set -u
DF=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
HTTP_PORT=${LS_HTTP_PORT:-18092}
HTTPS_PORT=${LS_HTTPS_PORT:-18091}

pkill -f "opt/agy/language_server" 2>/dev/null
sleep 1

# 显式传端口，避免被外来环境变量改掉
cd "$HOME" || exit 1
setsid env LS_HTTP_PORT="$HTTP_PORT" LS_HTTPS_PORT="$HTTPS_PORT" \
  proot-distro login debian -- bash -c "/opt/agy/start_official.sh >>/root/ls.log 2>&1" \
  </dev/null >/dev/null 2>&1 &

for i in $(seq 1 45); do
  code=$(curl -s -o /dev/null -w "%{http_code}" "http://127.0.0.1:$HTTP_PORT/" --max-time 2 2>/dev/null)
  [ "$code" = "200" ] && { echo "LS up on $HTTP_PORT after ${i}s"; exit 0; }
  sleep 1
done

echo "超时：$HTTP_PORT 没起来，看 $DF/root/ls.log"
exit 1
