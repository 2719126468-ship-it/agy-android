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
LSPORT=${LS_PORT:-18091}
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

cmd_up() {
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
import json,os,sys,urllib.request,ssl,glob
df, lsp = sys.argv[1], sys.argv[2]
# 发现文件名是 hub_<httpPort>.json，不是 https 端口
cands = []
for p in glob.glob(f"{df}/root/.gemini/antigravity/daemon/hub_*.json"):
    try:
        d = json.load(open(p))
    except Exception:
        continue
    if str(d.get("httpsPort")) == str(lsp):
        cands.append((os.path.getmtime(p), d))
if not cands:
    print("!! 没找到 httpsPort=%s 的发现文件" % lsp); raise SystemExit(1)
d = max(cands, key=lambda x: x[0])[1]
http_port, csrf = d["httpPort"], d["csrfToken"]
ctx = ssl._create_unverified_context()
req = urllib.request.Request(f"http://127.0.0.1:{http_port}/auth/mint", data=b"{}", method="POST",
    headers={"Content-Type":"application/json","x-codeium-csrf-token":csrf})
tok = json.load(urllib.request.urlopen(req, timeout=10))["bootstrapToken"]
print()
print("  Web UI : https://127.0.0.1:%s/#t=%s" % (lsp, tok))
print("  HTTP   : http://127.0.0.1:%s/" % http_port)
print("  CSRF   : %s" % csrf)
print("  上游   : http://127.0.0.1:18950 -> our-free-model")
PY
}

cmd_down() {
  pkill -f "opt/agy/language_server" 2>/dev/null
  pkill -f ofm_gateway_proxy.py 2>/dev/null
  echo "[ok] 已停"
}

cmd_status() {
  pgrep -f ofm_gateway_proxy.py >/dev/null && echo "代理: 运行中 ($GW)" || echo "代理: 停"
  pgrep -f "opt/agy/language_server" >/dev/null && echo "LS  : 运行中" || echo "LS  : 停"
  cmd_url 2>/dev/null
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