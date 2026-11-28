#!/data/data/com.termux/files/usr/bin/bash
# agy-ofm.sh —— 一条命令把 agy language_server 接到 dsh-our-free-model
#   up     起代理 + 起 LS，打印可直接打开的 Web UI 地址
#   down   全停
#   status 状态
#   url    只打印当前 UI 地址（含 #t= bootstrap token）
set -u
HERE="$(cd "$(dirname "$0")/.." && pwd)"
DF=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
PROXY="$HERE/scripts/ofm_gateway_proxy.py"
LOG="$HERE/.ofm-gateway.log"
# 注意：容器里那个 LS 的端口必须避开 APK 用的 18091/18092。
# 两边撞端口时，APK 自己的 LS 绑不上就退出了，而 MainActivity 探活会拿到
# 对方实例的 200，误以为就绪，然后加载一个 csrfToken 为空（或已被消耗）的
# 页面 -> #root 空 -> 全黑。历史上就是这么翻的。
LSPORT=${LS_PORT:-18391}
GW=${OFM_LISTEN:-18950}

ofm_key() {
  python3 - <<'PY' 2>/dev/null
import json,os
p=os.path.expanduser("~/.dsh/our-free-model/settings.json")
print(json.load(open(p)).get("forwardKey",""))
PY
}

wait_port() { # host port timeout
  local h=$1 p=$2 t=${3:-30} i=0
  while [ $i -lt $t ]; do
    if curl -s -o /dev/null --max-time 1 "http://$h:$p/" 2>/dev/null || \
       curl -s -o /dev/null --max-time 1 "http://$h:$p/v1/models" 2>/dev/null; then return 0; fi
    sleep 1; i=$((i+1))
  done
  return 1
}

prune_discovery() {
  # LS 退出时不一定删干净发现文件，留着会让 cmd_url 去连死端口。
  python3 /data/data/com.termux/files/home/agy-android/scripts/prune-discovery.py "$DF"
}

cmd_up() {
  prune_discovery
  pkill -f ofm_gateway_proxy.py 2>/dev/null; sleep 0.5
  OFM_KEY="$(ofm_key)" OFM_LISTEN=$GW nohup python3 "$PROXY" >>"$LOG" 2>&1 &
  sleep 2
  if ! wait_port 127.0.0.1 $GW 15; then echo "!! 网关代理没起来，看 $LOG"; return 1; fi
  echo "[ok] 网关代理 127.0.0.1:$GW -> our-free-model:18901"

  pkill -f "opt/agy/language_server" 2>/dev/null; sleep 1
  ( cd "$HOME" && proot-distro login debian -- bash -c "/opt/agy/start_gw.sh >>/root/ls.log 2>&1" </dev/null & ) 
  local i=0
  while [ $i -lt 40 ]; do
    if [ -f "$DF/root/.gemini/antigravity/daemon/hub_$LSPORT.json" ]; then
      local ts; ts=$(stat -c %Y "$DF/root/.gemini/antigravity/daemon/hub_$LSPORT.json" 2>/dev/null || echo 0)
      [ "$ts" -gt $(( $(date +%s) - 60 )) ] && break
    fi
    sleep 1; i=$((i+1))
  done
  sleep 2
  cmd_url
}

cmd_url() {
  python3 - "$DF" "$LSPORT" <<'PY'
import json, os, sys, urllib.request, glob
df, https_port = sys.argv[1], sys.argv[2]

cands = []
for f in glob.glob(f"{df}/root/.gemini/antigravity/daemon/hub_*.json"):
    try:
        d = json.load(open(f))
    except Exception:
        continue
    if str(d.get("httpsPort")) == str(https_port):
        cands.append((os.path.getmtime(f), d))
if not cands:
    print("!! 没找到 httpsPort=%s 的发现文件" % https_port)
    raise SystemExit(1)

d = max(cands, key=lambda x: x[0])[1]
http_port, csrf = d["httpPort"], d["csrfToken"]

# 注意：认证必须带 Origin，否则 /auth 返回 Forbidden Origin
req = urllib.request.Request(
    f"http://127.0.0.1:{http_port}/auth/mint", data=b"{}", method="POST",
    headers={"Content-Type": "application/json",
             "x-codeium-csrf-token": csrf,
             "Origin": f"http://127.0.0.1:{http_port}"})
try:
    tok = json.load(urllib.request.urlopen(req, timeout=10))["bootstrapToken"]
except Exception as e:
    print("!! LS 没在 %s 上回话（%s）" % (http_port, e))
    print("   先起：bash ~/agy-android/scripts/agy-ofm.sh up")
    raise SystemExit(1)

print()
print("  浏览器 / WebView 打开这个（HTTP，不会有证书告警）：")
print("    http://127.0.0.1:%s/#t=%s" % (http_port, tok))
print()
print("  HTTPS（自签证书，只给 gRPC 用，浏览器会拦）：")
print("    https://127.0.0.1:%s/" % https_port)
print("  CSRF: %s" % csrf)
PY
}

cmd_official() {
  # 官方模式：不接网关，走 agy 自己账号。登录后别重启，否则 token 丢。
  pkill -f "opt/agy/language_server" 2>/dev/null; sleep 1
  ( cd "$HOME" && proot-distro login debian -- bash -c \
      "/opt/agy/start_official.sh >>/root/ls.log 2>&1" </dev/null & )
  sleep 12
  cmd_url
}

case "${1:-up}" in
  up) cmd_up ;;
  official) cmd_official ;;
  down) cmd_down ;;
  status) cmd_status ;;
  url) cmd_url ;;
  *) echo "用法: $0 {up|official|down|status|url}"; exit 2 ;;
esac