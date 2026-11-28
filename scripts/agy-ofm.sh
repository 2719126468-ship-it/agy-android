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
  # 端口不再写死：LS 的 --http_server_port 会被环境变量覆盖，
  # 实际情况可能是 18092 / 18392 / 任何值。直接从发现文件里找活的那个。
  python3 - "$DF" <<'PY'
import glob, json, os, sys, urllib.request

df = sys.argv[1]
daemon = os.path.join(df, "root/.gemini/antigravity/daemon")

best = []
for f in glob.glob(os.path.join(daemon, "hub_*.json")):
    try:
        d = json.load(open(f))
        port = int(d.get("httpPort") or 0)
        csrf = d["csrfToken"]
    except Exception:
        continue
    # 用 / 能不能 200 判断这个端口是不是活的
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=2) as r:
            if r.status != 200:
                continue
    except Exception:
        continue
    best.append((os.path.getmtime(f), port, csrf, d.get("httpsPort")))

if not best:
    print("!! 没有活着的 language_server")
    print("   先起：bash ~/agy-android/scripts/start-ls.sh")
    raise SystemExit(1)

best.sort(key=lambda x: x[0])
_, port, csrf, https_port = best[-1]

req = urllib.request.Request(
    f"http://127.0.0.1:{port}/auth/mint", data=b"{}", method="POST",
    headers={"Content-Type": "application/json",
             "x-codeium-csrf-token": csrf,
             "Origin": f"http://127.0.0.1:{port}"})
try:
    tok = json.load(urllib.request.urlopen(req, timeout=10))["bootstrapToken"]
except Exception as e:
    print("!! mint 失败: %s" % e)
    raise SystemExit(1)

print()
print("  浏览器 / WebView 打开这个（HTTP，不会有证书告警）：")
print("    http://127.0.0.1:%s/#t=%s" % (port, tok))
print()
print("  HTTPS（自签证书，浏览器会拦）: https://127.0.0.1:%s/" % https_port)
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

cmd_down() {
  pkill -f ofm_gateway_proxy.py 2>/dev/null && echo "[ok] 网关代理已停"
  pkill -f "opt/agy/language_server" 2>/dev/null && echo "[ok] language_server 已停"
  pkill -f "start_gw.sh" 2>/dev/null
  pkill -f "start_official.sh" 2>/dev/null
  sleep 1
  prune_discovery
  echo
  echo "  端口占用情况（App 用的是 18091/18092）："
  for p in 18091 18092 18391 18392 18901 18950; do
    if curl -s -o /dev/null --max-time 1 "http://127.0.0.1:$p/" 2>/dev/null; then
      echo "    $p  仍被占用"
    else
      echo "    $p  空闲"
    fi
  done
  echo
  echo "  想用 App 的话现在可以直接打开了。"
}

cmd_status() {
  echo "=== 端口 ==="
  for p in 18091 18092 18391 18392 18901 18950; do
    # 注意：curl 连不上时 -w 仍会打出 000，所以不能靠 || 兜底，要自己判 000
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$p/healthz" 2>/dev/null)
    [ -z "$code" ] && code="---"
    [ "$code" = "000" ] && code="空"
    code2=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$p/v1/models" 2>/dev/null)
    [ -z "$code2" ] && code2="---"
    [ "$code2" = "000" ] && code2="空"
    printf '  %-6s healthz=%-5s v1=%s\n' "$p" "$code" "$code2"
  done

  echo
  echo "=== 谁在跑 ==="
  if pgrep -f "opt/agy/language_server" >/dev/null 2>&1; then
    echo "  language_server: 有"
    ps -A -o pid,args 2>/dev/null | grep "opt/agy/language_server" | grep -v grep \
      | sed 's/.*\(--http_server_port [0-9]*\).*/  \1/;s/.*\(--https_server_port [0-9]*\).*/  \1/' | head -4
  else
    echo "  language_server: 无"
  fi
  pgrep -f ofm_gateway_proxy.py >/dev/null 2>&1 \
    && echo "  网关代理: 有" || echo "  网关代理: 无"

  echo
  echo "=== 发现文件 ==="
  ls -lt "$DF/root/.gemini/antigravity/daemon/"hub_*.json 2>/dev/null | head -5 \
    | awk '{print "  " $NF "  " $6" "$7" "$8}'
  [ -d "$DF/root/.gemini/antigravity/daemon" ] || echo "  (无)"
}

case "${1:-up}" in
  up) cmd_up ;;
  official) cmd_official ;;
  down) cmd_down ;;
  status) cmd_status ;;
  url) cmd_url ;;
  yield)
    # 把端口让给 App：停掉 Termux 侧的实例
    echo "[..] 停 Termux 侧 language_server，给 App 让出 18091/18092"
    pkill -f "opt/agy/language_server" 2>/dev/null
    pkill -f "start_gw.sh" 2>/dev/null
    pkill -f "start_official.sh" 2>/dev/null
    pkill -f ofm_gateway_proxy.py 2>/dev/null
    sleep 2
    prune_discovery
    for p in 18091 18092; do
      if curl -s -o /dev/null --max-time 1 "http://127.0.0.1:$p/" 2>/dev/null; then
        echo "  $p 仍被占用（可能是 App 自己的实例，正常）"
      else
        echo "  $p 已空出"
      fi
    done
    echo
    echo "  现在可以打开 Antigravity App 了。"
    ;;
  *) echo "用法: $0 {up|official|down|status|url|yield}"; exit 2 ;;
esac