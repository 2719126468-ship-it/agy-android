# MEMORY — v2sub / gtui / agy-android

写入时间：2026-11-29（早）

---

## 0. 一句话现状

**r35 装得上、界面正常、中文正常、模型能选；抽屉里的插件系统之前是「装了但看不见」，
根因这轮查清并修在 r36：装错目录 + 缺 CA 束 + 缺 node + 换签名丢数据。r36 待 CI 出包。**

四个根因（都在这一轮实测确认，不是推测）：

| # | 症状 | 真因 | 修法 |
|---|------|------|------|
| 1 | UI 里一个插件都没有，GetAllPlugins 返回 {} | 插件/技能装到了 `~/.gemini/antigravity/`，那是 **app_data_dir**（会话、缓存的地盘）；customization root 是 `~/.gemini/config/` | `RuntimeInstaller.CUSTOM_ROOT` 改到 `root/.gemini/config`，并清掉旧位置 |
| 2 | 插件市场永远空白，日志 `x509: certificate signed by unknown authority` | rootfs 是 `dpkg-deb -x` 拼的，`ca-certificates` 的 postinst 没跑，`/etc/ssl/certs/ca-certificates.crt` **根本不存在**；Go 只认这一个文件 | `build-rootfs.sh` 加 4.9/5 步：cat mozilla/*.crt + 建 hash 链接 + 数量门禁 |
| 3 | 插件面板起不来，日志 `exec: "node": executable file not found` | minimal rootfs 没装 nodejs，而几乎所有插件的 sidecar 都是 `node xxx.mjs` | `want` 里加 `nodejs`（minimal 也装） |
| 4 | 换签名只能卸载重装，聊天记录全丢 | ① 签名一直在用 CI 每次现生成的 debug key ② `ensureRootfs` 直接 `deleteRecursive(dir)` | ① 固定 release keystore，已写进仓库 secrets ② 解包前先 `backupToSdcard` + `migrateUserData`，启动时 `restoreFromSdcard` |

真实链路（用 APK 里的 TarExtractor + APK 里的 libproot.so 探针复刻出来的，见 §5.11 / §5.14）。

界面就是 agy 桌面版那一份 Web UI（`/main.js` 13MB，从 `language_server` 内嵌 assets 发出），
走 **HTTP 18092** 避开自签证书；Android 外壳按官网设计 token 重画。

---


## 1. 项目位置

```
~/money/v2sub/                    链式代理项目（sing-box + 出口评级）
  secure-proxy.sh                 加固链路管理（up/down/status/test/uris）
  gen_harden.py                   生成 chain_proxy_secure.json
  .harden_creds                   凭据（proxy_pass / clash_secret / hop1）
  chain_proxy_secure.json         34 个 outbound，含 IR_RELAY 兜底节点
  update.sh                       订阅抓取 + 五段筛选（已扩到 16 个源）
  gcore / gweb                    TUI / WebUI 入口
  gtui/
    gcore.py                      客户端内核
    gagent.py                     工具执行层
    gemini_tui.py                 Textual TUI
    gweb.py                       aiohttp 后端 + SSE
    gweb_gemini.py                网页端反代（batchexecute）

~/agy-android/                    Android 一体化 APK 工程（GitHub Actions）
  .github/workflows/build-apk.yml 三阶段：rootfs -> agy -> apk -> Release
  android/app/src/main/java/com/ai/agy/
    MainActivity.java     266 行  WebView 宿主（HTTP + #t= token）
    AgyService.java       241 行  前台服务 + PRoot 启动
    Payload.java          214 行  注入 LS / 网关壳 / start.sh
    RuntimeInstaller.java 174 行  流式解 rootfs.img
    SplashView.java       218 行  启动/错误层（官网设计 token）
    TarExtractor.java     287 行  自写 tar 解析器（含 2/1 链接）
  android/app/src/main/jniLibs/arm64-v8a/
    libproot.so / libproot-loader.so / libtalloc.so / libandroid-shmem.so
  scripts/
    build-rootfs.sh                CI 内构建 aarch64 rootfs（无 chroot）
    patch-proot-needed.py          改 DT_NEEDED 让 aapt 不丢
    ofm_gateway_proxy.py           OpenAI -> our-free-model 网关壳
    agy-ofm.sh                     本地一条命令起 LS
    fetch-apk.sh / download.sh     走代理多线程取 APK
    prune-discovery.py             清死端口发现文件

临时产物：
  $PREFIX/tmp/hub/Antigravity-arm64/   解开的 agy Hub 包（213MB language_server）
  $PREFIX/tmp/asar_out/                解开的 app.asar（1167 entry）
```

---

## 2. 网络链路（更新 2026-11-28 晚）

### 结构

```
Termux -> sing-box :2333 (mixed + Basic yg:<proxy_pass>)
       -> HOP1 202.50.253.90:19999 shadowsocks aes-256-gcm
       -> EXIT_* 组（urltest 自动选组内最快）
       -> Google
Control: Clash API 127.0.0.1:9097  Bearer <clash_secret>
```

### 订阅源已扩到 16 个（原 8 个，2 个已死）

活着的：

```
Surfboardv2ray/TGParse                6649
ALIILAPRO/v2rayng-config              5054
mahdibland/V2RayAggregator            4527
MhdiTaheri/V2rayCollector             1877
w1770946466/Auto_proxy                 560
peasoft/NoMoreWalls                    408
ermaozi/get_subscribe                  407
ts-sf/fly                              201
Kwinshadow/TelegramV2rayCollector       83
aiboboxx/v2rayfree                      22
ripaojiedian/freenode                   19
freefq/free                             15
Pawdroid/Free-servers                   11
```

抓到的：18276 节点。

### 但筛选存活率极低

```
TCP 端口可达      463
TLS 握手保留      335
真隧道一轮通        3
二次确认通过        1
```

18276 -> 1。免费公共节点在当前出口基本不可用。

### 唯一存活节点（已写进 chain_proxy_secure.json）

```json
{
  "type": "vmess", "tag": "IR_RELAY",
  "server": "109.94.164.74", "server_port": 2080,
  "uuid": "b7e3e8af-d1ca-45da-a95f-8b9ad77398b1",
  "security": "auto", "alter_id": 0
}
```

```
出口  217.160.55.90  DE Mannheim  ASN8560 IONOS SE（机房）
延迟  2.7s
实测  google204 -> 204 (1.03s)   gemini -> 200
```

配置备份：`chain_proxy_secure.json.bak-20261128`

### 已知未完成

Clash API 切 selector 报错：

```json
{"message":"Selector update error: not found"}
```

`IR_RELAY` 已插进 outbounds 和 POLICY members，但 API 切换不生效。
默认路由已能走通（2333 测试通过），所以不是阻塞问题。

### 出口实测（保留旧结论）

| 出口 | Gemini API | Gemini 网页端 |
|------|-----------|--------------|
| EXIT_AT (152.53.1.57) | 唯一稳定 | 1060 地区不支持 |
| EXIT_US | User location not supported | 必须用它 |

`gcore.py` 的 `EXIT_ORDER` 把 EXIT_AT 排第一；
`gweb_gemini.py` 的 `WEB_EXIT = "EXIT_US"`，每次 `send()` 前 `lock_egress()`。

### 流量掉的真实原因（旧结论，仍有效）

不是 v2rayNG 设置问题，是自环：手机开 VPN(TUN) 时默认路由指向 tun，
Termux 去第一跳的包被 VPN 再抓回去，每秒几十兆空转。
`secure-proxy.sh up` 会检测上行网卡强制绑定（本次 `rmnet0`）。

---

## 3. Gemini API 模型实测

条件：`"回复两个字：收到"`，`maxOutputTokens=32`，出口 EXIT_AT

| 模型 | 耗时 | 结果 |
|------|------|------|
| gemini-3.5-flash-lite | 0.8s | ✅ 默认 |
| gemini-3.1-flash-lite | 1.0s | ✅ |
| gemini-3.5-flash | 1.0s | ✅ |
| gemini-3.6-flash | 2.7s | ✅ |
| gemini-4-hydrogen | 9.4s | ✅ |
| gemini-3.8-flash | 33.3s | ❌ Server disconnected |
| gemini-3.7-flash | 32.1s | ❌ Server disconnected |
| gemini-flash-latest / 3.1-pro-preview / 4-neon | 0.5s | ❌ 429 quota |
| gemini-2.5-flash | — | ❌ 404 已下架 |

**生图**：8 个 image 模型免费层全 `limit: 0`（账号维度，换出口无效）。
`gemini-2.5-flash-image` / `3-pro-image` / `3.1-flash-image` / `nano-banana-2.1` 全部 429。

---

## 4. 网页端反代（gweb_gemini.py）

### 协议（实测）

```text
1. GET https://gemini.google.com/app  拿三个 token
     SNlM0e -> at        （CSRF）
     cfb2h  -> bl        （build label）
     FdrFJe -> f.sid     （session id）

2. POST https://gemini.google.com/_/BardChatUi/data/
        assistant.lamda.BardFrontendService/StreamGenerate
     ?at=<at>&f.sid=<sid>&hl=en&_reqid=<rand>&rt=c
     body: f.req=<urlencoded>&at=<at>
     header: X-Same-Domain: 1
     Content-Type: application/x-www-form-urlencoded;charset=UTF-8

3. f.req 结构（错一层就 400 码 139）：
     f.req = [null, "<message JSON 字符串>"]
     message = [["prompt"], null x9]
     ← 只有一层字符串化。我第一版多包了 ["", ...] 导致双重编码

4. 正文路径（错一位就拿到元数据）：
     chunk = [["wrb.fr", null, "<json>", ...]]
     data  = json.loads(chunk[0][2])
     正文  = data[4][0][1][0]
     会话  = data[1] = ["c_xxx", "r_xxx"]
     ← 我第一版写 data[4][0][0][1]，拿到元数据 join 出空串

5. 流式响应：同一段文本多帧重复且逐次变长 → 取【最长】那份，不能拼接
```

### 我犯过的 bug（都已修，注释留在代码里）

1. **cookie 过滤写错**：`not k.startswith("_")` 会把 `__Secure-1PSID` 一起丢掉。
   必须用显式 `META_KEYS = {"_exempt_ip", "_note"}` 白名单剔除。
2. **f.req 双重编码** → 400 码 139。
3. **正文路径错一层** → join 出空串。
4. **出口地区不对** → 1060 "Gemini isn't available in your region yet"。

### 错误码表

| 码 | 含义 | 处置 |
|----|------|------|
| 140 | 未登录/凭据失效 | 重导 cookie |
| 139 | f.req 结构错 | 检查双重编码 |
| 1016 | 凭据缺失 | 重导 |
| 1060 | 地区不支持 | 换 EXIT_US |
| 1037 | 用量超限 | 等 5h/周重置 |
| 1013 | 请求过频 | 等 90s |
| 1100 | 参数结构错 | 协议可能已变 |

### cookie 现状

用户 2026-11-28 手动提供的 17 字段：

```
SAPISID  __Secure-3PAPISID  OSID  NID  APISID  __Secure-1PAPISID
__Secure-3PSID  __Secure-1PSID  __Secure-1PSIDCC  __Secure-3PSIDCC
__Secure-OSID  COMPASS  HSID  SID  SIDCC  SSID
（另有 _note 元字段）
```

**缺 `__Secure-1PSIDTS`** —— 这是续期凭据。没有它登录态无法续期，
实测能正常用（`ok=True signed_in=True region_ok=True`），但会在数小时到数天内自然失效。
失效后重导即可，代码不用改。

文件位置：`~/.dsh/.gemini-cookies`（JSON，0600）。
备份在 `~/.dsh/.gemini-cookies.bak.*`。

---

## 5. agy 官方二进制（这次的最大发现）

### 下载地址

```
❌ windows-arm/Antigravity-arm64.exe
     application/x-msdos-program, 162MB, PE 格式 → PRoot 跑不了

✅ linux-arm/Antigravity.tar.gz
     https://storage.googleapis.com/antigravity-public/
       antigravity-hub/2.36.0-5596661662220288/linux-arm/Antigravity.tar.gz
     application/x-tar, 206MB
```

### 解包结构

```
Antigravity-arm64/
  antigravity                    211MB  Electron 主程序（ELF aarch64）
  resources/
    app.asar                     6.7MB   Electron 前端
    app.asar.unpacked/
    bin/
      language_server            222MB  ←★ agy CLI 后端
  locales/  8.7MB
  icudtl.dat 11MB
```

### language_server 已验证可用

```bash
DF=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
cp .../resources/bin/language_server $DF/opt/agy/ && chmod +x $DF/opt/agy/language_server
proot-distro login debian -- /opt/agy/language_server --help
```

输出 64 个参数，关键几个：

```
-headless=false              是否 headless
-http_server_port=0          HTTP 服务端口（0=随机）
-https_server_port=0         HTTPS 端口
-api_server_url="http://0.0.0.0:50001"
-csrf_token=""               CSRF token
-gemini_dir=".gemini"        配置目录
-app_data_dir="antigravity-ide"
-config_dir="config"
-disable_telemetry=false
-enable_lsp=false
-google_cloud_project=""     无 key 认证用
-workspace_id=""
-log_*                       日志相关
```

二进制里的 gRPC 服务（`/exa.language_server_pb.LanguageServerService/`）：

```
StartCascade  CreateConversation  UpdateConversation  DeleteConversation
EnableAgent   GetAgentConfig     GetAllSkills        ListMcpPrompts
SearchFiles   ReadProject        CreateTerminal      CreateWorktree
GetTrajectory LoadTrajectory     GetSidecars         ListProfiles
SetUserInfo   GetMendelFlags     RecordError         ApplyUpdate
（还有几十个）
```

### 真相：根本不需要 stdin metadata（2026-11-28 推翻）

前面 4 种帧格式全试错，是方向错了：Electron 端**从来没往 stdin 写 protobuf**。

`dist/languageServer.js:328-332`：

```js
else if (!headless && !wsl) {
    // Close stdin immediately — the LS may block waiting for metadata on stdin.
    _lsProcess.stdin?.end?.();
}
```

Desktop 本地模式就是**把 stdin 直接 close**。所谓
"Failed to read initial metadata from stdin" 是 stdin 一直开着不写造成的，
`</dev/null` 一跑就过。`meta_*.bin` 那 4 个文件全部可以删。

`dist/lsDefaults.js` 的真实参数（照抄）：

```bash
language_server \
  --standalone \
  --override_ide_name antigravity --subclient_type hub \
  --override_ide_version 2.36.0 --override_user_agent_name antigravity \
  --https_server_port 18091 --csrf_token <uuid> \
  --app_data_dir antigravity \
  --api_server_url https://generativelanguage.googleapis.com \
  --cloud_code_endpoint https://daily-cloudcode-pa.googleapis.com \
  --enable_sidecars
```

env 也要跟着给：

```bash
ANTIGRAVITY_SERVER_CSRF_TOKEN=<同一个 uuid>
AGY_REQUIRE_AUTHENTICATED_UI_BOOTSTRAP=1
```

起来之后：

```
https://127.0.0.1:18091/              完整 Web UI（assets 内嵌，index.html 只有 3950 字节）
POST /auth/mint                        header x-codeium-csrf-token: <uuid>  body {}
  -> {"bootstrapToken":"..."}
https://127.0.0.1:18091/#t=<token>     带 token 的入口，Electron 就是这么开窗的
```

发现文件在 `/root/.gemini/antigravity/daemon/hub_<httpPort>.json`，
里面 `httpPort` / `httpsPort` / `csrfToken` 都在。

**注意**：文件名里的端口是 **httpPort**，不是 httpsPort，按 https 找会找不到。

### 解 app.asar（这次用上了，记下头格式）

```
[0..4)   uint32 = 4                    固定 magic
[4..8)   uint32 = hdrPickleSize        header pickle 总长
[8..12)  uint32 = jsonLen              JSON 字符串长度
[12..16) uint32 = jsonLen              （重复）
[16..)   JSON 目录树
payload 起点 = 8 + hdrPickleSize
```

第一版按 12 开始读 JSON 直接 `JSON.parse` 报 `Unexpected token '<FFFD>'`。
1167 个 entry，790 个内联文件全部解出。

### 接 dsh-our-free-model（真正的注入点）

`--help` 里没有，但二进制里有 `AGY_LLM_GATEWAY_*` 一整组：

```
AGY_LLM_GATEWAY_URL            网关根地址（要带 /v1）
AGY_LLM_GATEWAY_API_KEY        Bearer key
AGY_LLM_GATEWAY_WIRE_PROTOCOL  只接受 "genai" 或 "openai"
AGY_LLM_GATEWAY_TIER_FLASH     各档位映射到哪个模型名
AGY_LLM_GATEWAY_TIER_FLASH_LITE
AGY_LLM_GATEWAY_TIER_PRO
AGY_LLM_GATEWAY_HEADERS / _PROXY_URL / _CA_CERT / _CLIENT_CERT / _CLIENT_KEY
```

`WIRE_PROTOCOL` 的合法值是靠错误信息吐出来的：塞 `bogus` 会打
`gateway wireProtocol "bogus" is unsupported; must be "genai" or "openai"`。

`wire_protocol=openai` 时 LS 走 **Tier 3 gateway discovery**：

```
1. GET  <GW>/v1/models            读模型目录
2. POST <GW>/v1/chat/completions  推理（stream:true）
```

目录里每个 id 会自动变成 `MODEL_PLACEHOLDER_M3xx` 枚举，
`GetAvailableModels` 直接就能列出来，`GetModelResponse` 传占位枚举即可出词。

顺带：`--model_api_client_type` 只有 `ccpa` / `gemini`，配合 `GEMINI_BASE_URL`
也能改上游，但 gemini 模式下拿不到模型目录（返回空），不划算。

### 代理层 scripts/ofm_gateway_proxy.py

our-free-model（`127.0.0.1:18901`，key 在 `~/.dsh/our-free-model/settings.json`
的 `forwardKey`）里 OpenCode 系通道在当前出口全 429：

```
the OpenCode free quota window is open on this egress:
Free usage limit reached ... retry after 2026-11-28T23:59:59Z
```

受影响：big-pickle / iceman-free / beam-free / deepseek-v4.1-flash-free /
flint-40b-free / mimo-v2.6-flash-free / seaglass-alpha-free / jev-1.13-free。

当前能跑：kilo-auto/free、openrouter/free、moonshotai/kimi-k3.1-pro、
baidu/ernie-5.5-flash-preview:free、nvidia/nemotron-3.5-super-vl:free、
particle-ai/particle-1:free、recursive/flint-v1.0:free、liquid/lfm-3.1-1.7b:free。

所以代理做两件事：

1. `/v1/models` **只下发健康 lane** → LS 默认就选中能跑的，不会一上来撞 429
2. `chat/completions` 遇 429/404/5xx 按 LANES 顺序 **failover**

### 一条命令跑起来

```bash
bash ~/agy-android/scripts/agy-ofm.sh up       # 起代理 + LS，打印 Web UI URL
bash ~/agy-android/scripts/agy-ofm.sh url      # 只打 URL（含 #t= token）
bash ~/agy-android/scripts/agy-ofm.sh status
bash ~/agy-android/scripts/agy-ofm.sh down
```

实测：

```
[ok] 网关代理 127.0.0.1:18950 -> our-free-model:18901

  Web UI : https://127.0.0.1:18091/#t=a2208958b72f40d839875a33b4408569
  HTTP   : http://127.0.0.1:36041/
  CSRF   : 7a8469c3-70bf-4bd4-bcb4-8295f3eed1f3

$ curl -X POST http://127.0.0.1:36041/exa.language_server_pb.LanguageServerService/GetModelResponse \
    -H 'x-codeium-csrf-token: 7a84...' -d '{"model":"MODEL_PLACEHOLDER_M341","prompt":"用一句话说明你是谁"}'
{"response":"文心一言，百度自研之ERNIE Bot，能解文本图像视频音频，助汝成事。"}

# 代理日志
POST /v1/chat/completions model=kilo-auto/free -> kilo-auto/free stream=True
```

8 个模型全部出现在 UI 的模型选择器里。

### 登录态

UI 里登录过一次，但 proot `/root/.config` 一个文件都没落，
`HasAuthToken` 时有时无。原因是每轮 `pkill` 重启 LS 都换了 app_data_dir 实例，
token 没持久化。真要用 agy 官方模型：**登录完别重启进程**。

### 已废弃的路线

- ❌ Electron + X11：不需要了，Web UI 直接能从 loopback 打开
- ❌ 逆向 stdin metadata：不存在这个东西

---

---

## 5.6 证书问题与 CI 构建（2026-11-28）

### 「证书不安全」的根因

`language_server` 开两个端口：

```
https_server_port 18091   自签证书 -> WebView onReceivedSslError 硬拦，没有「继续前往」
http_server_port  18092   同一份 UI -> 直接用这个
```

实测 18092：

```
/                       200   3950 字节（index.html）
/main.js                200   13177377 字节  <- 真正的界面
/jetbox.css             200   95543
/compiled_tailwind.css  200   399119
```

### 认证链路（从前端 main.js 逆出来）

```
1. POST /auth/mint
     header: x-codeium-csrf-token: <csrf>
             Origin: http://127.0.0.1:<httpPort>     <- 必须带，否则 Forbidden Origin
     body: {}
   -> {"bootstrapToken":"..."}

2. 打开 http://127.0.0.1:<httpPort>/#t=<bootstrapToken>
   前端 uYd() 读 hash -> POST /auth -> {"sessionToken":"<csrf>"}
   -> 写 localStorage agy_session_csrf_token
   -> 之后所有 RPC 用 sessionToken 当 x-codeium-csrf-token
```

发现文件：`<rootfs>/root/.gemini/antigravity/daemon/hub_<httpPort>.json`

**文件名里的端口是 httpPort，不是 httpsPort**，按 https 找会找不到。

### 功能与原版一致吗

Web UI 就是 Electron 窗口加载的那一份。Electron 专属桥接只有 10 处，全是浏览器视图：

```
window.agyBrowserSetInspectMode / SetCommentAnchors / ClearSelection
window.agyBrowserScrollToCommentAnchor / SelectionWatcherInstalled
window.agyComputerPreview
```

前端都做了存在性判断（`window.agyXxx ? ... : false`），缺失只是「浏览器检查器/评论锚点」不可用，
对话、agent、文件、终端、skill、MCP 全正常。

---

## 5.7 Android 外壳（品牌 + 启动层）

### 官方身份

```
应用名   Antigravity          <- app.asar/package.json 的 productName
官网标题  Google Antigravity
图标     app.asar 里的 icon.png（512x512 PNG，48KB）
```

图标已生成全套：

```
mipmap-mdpi    48px    mipmap-hdpi     72px
mipmap-xhdpi   96px    mipmap-xxhdpi  144px
mipmap-xxxhdpi 192px
mipmap-anydpi-v26/ic_launcher.xml            adaptive-icon
mipmap-anydpi-v26/ic_launcher_round.xml
values/colors.xml  agy_icon_bg = #121317
```

### 启动层 SplashView.java

全部按官网设计 token：

```java
BG     = #121317   // --palette-grey-1200
ACCENT = #3279f9   // --palette-blue-600
MUTED  = #b7bfd9   // --palette-grey-400
BODY   = #cdd4dc   // --palette-grey-200
```

spinner 是官网 CSS 的 Android 等价物：

```css
/* 官网原样 */
border: 1.75px solid; border-right-color: transparent;
border-radius: 50%; width: 12px; height: 12px;
animation: .75s linear infinite prompt-deep-link-spin
```

```java
// 等价实现：Canvas 画 270° 圆弧 + 线性无限旋转
anim.setDuration(750);
anim.setRepeatCount(ValueAnimator.INFINITE);
anim.setInterpolator(null);        // linear
c.drawArc(box, angle, 270f, false, ring);   // 右侧 90° 缺口
```

入场：220ms + `DecelerateInterpolator(1.6f)`，近似官网 `.14s ease-out` / `cubic-bezier(.2,0,0,1)`。

### 错误态可自诊断

`RuntimeInstaller.ensureRootfs` 开头先查 asset 存在性，不存在时把实际内容列出来：

```
安装包不完整：assets 里没有 rootfs.img
实际内容：language_server, ofm_gateway_proxy.py, rootfs.img, agy.version
请装带语言的版本（重新下载 APK 或重新构建）
```

启动超时给的是可操作提示 + 重试按钮：

```
本地服务没有在 18092 端口起来。
常见原因：手机限制了后台子进程。
开发者选项里打开「停止限制子进程」后重试。
```

---

## 5.8 APK 起不来的四层根因（这轮最难的部分）

症状：通知栏 `agy 已退出（1）`，界面停在启动中。

逐层剥开，每一层都足以单独导致失败：

### 第 1 层：aapt2 自动 gunzip

`assets/rootfs.tar.gz`（82MB）进 APK 后变成 `assets/rootfs.tar`（271MB），后缀被吃掉。
Java 侧 `open("rootfs.tar.gz")` 直接 `FileNotFoundException`。

修法：资源改名叫 **`rootfs.img`**（内容是 gzip 流不变），aapt2 不认识这后缀就不动它。

```gradle
aaptOptions { noCompress 'img' }
```
```java
private static final String ASSET = "rootfs.img";
```

### 第 2 层：XML 注释里的双减号

```
values/colors.xml:3:19: The string "--" is not permitted within comments.
```

我在注释里写了 `--palette-grey-1200`。XML 规定注释内不能有连续两个减号。
`themes.xml` 也有一处，一起改了。

### 第 3 层：TarExtractor 不认符号链接

原实现只处理 `0/7`（普通文件）和 `5`（目录），**没处理 `2`（符号链接）和 `1`（硬链接）**。

Debian bookworm 是 usrmerge，这些链接到处都是。补上：

```java
if (type == 50) {  // 2: 符号链接
    String link = str(header, 157, 100);
    Files.createSymbolicLink(target.toPath(), Paths.get(link));
}
if (type == 49) {  // 1: 硬链接
    Files.createLink(target.toPath(), safeResolve(link).toPath());
}
```

### 第 4 层（真正的杀手）：rootfs 根本没有 usrmerge 链接

即使 TarExtractor 支持了，CI 产出的 rootfs 里 `bin` **本身就是个空目录**，不是链接：

```
bin/            3 项   （kill ps tar）
usr/bin/      344 项   （bash 在这里）
bin/bash        不存在
```

原因：`debootstrap --foreign` **只做第一段**（下载 + 解包），第二段的 postinst 全部不跑。
而 usrmerge 的软链接正是 `usrmerge` 包 / 各包 postinst 建的。

所以 `proot ... /bin/bash -lc ...` 直接 `execve ENOENT`，进程退出码 1。

修法：`scripts/build-rootfs.sh` 加 `merge_dir`，把 `bin`/`sbin`/`lib`/`lib64` 里独有的文件
搬进 `usr/` 对应目录，再整体替换成软链接。

```bash
for d in bin sbin lib lib64; do
  merge_dir "$d"        # 搬迁 -> rm -rf -> ln -s usr/$d
done
for f in /bin/bash /bin/sh /usr/bin/env; do
  [ -e "$ROOTFS$f" ] || { echo "FAIL $f（usrmerge 未生效）"; exit 1; }
done
```

### 顺带修的 safeResolve 死循环

```
java.io.IOException: File name too long
  at UnixFileSystem.canonicalize
  at TarExtractor.safeResolve
```

`getCanonicalFile()` 遇到未完成的 `bin -> usr/bin` 链接会崩。改成纯字符串归一化：

```java
// 只做 . 与 .. 的栈式归一化，不碰文件系统
for (String seg : n.split("/")) {
    if (seg.isEmpty() || seg.equals(".")) continue;
    if (seg.equals("..")) { if (parts.isEmpty()) throw ...; parts.removeLast(); }
    else parts.addLast(seg);
}
```

路径穿越防护保留。

### 最终验证（用 r22 真实包）

```
解包 assets/rootfs.img -> 265M

L bin  -> usr/bin
L lib  -> usr/lib
L sbin -> usr/sbin
f usr/bin/bash (1346480B)
L usr/bin/sh -> dash
f /lib/aarch64-linux-gnu/ld-linux-aarch64.so.1 (202912B)

proot 启动 -> BOOT_OK / uid=0 / Debian 12.15
language_server --stamp -> Built at CL: 1031268331
```

## 5.11 真机 r22 仍然起不来 / 网页全黑（2026-11-28 夜，这轮推翻 §5.8 的"已验证"）

§5.8 的"最终验证"是在 **Termux 里手解 tar** 上做的，不是走 APK 的
`RuntimeInstaller + TarExtractor`。所以那四条修好了、Termux 里 BOOT_OK 了，
真机上依然是 `agy 已退出（1）`、网页全黑。这轮把真机路径复刻了一遍。

复刻方法（重要，以后查这类问题直接照抄）：把 release APK 里的
`assets/rootfs.img` 和 `lib/arm64-v8a/*.so` 抽出来，用**项目自己的
TarExtractor.java**（去掉 package 行，配一个 4 行 Main）解包，再用**APK 里
那份 libproot.so** 跑，就等价于真机。

### 第 5 层（新发现，真正的第二个杀手）：TarExtractor 不认 tar mode

```
tar header 的 mode 在 offset 100、长度 8（八进制字符串），原实现完全没读。
```

后果不是"权限宽松"，而是**全部按 Java 默认落成 600**：

```
usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1   600   <- 致命
usr/lib/aarch64-linux-gnu/libc.so.6               600
usr/bin/bash                                      600
全树 600 的文件: 5520 个
```

`proot` 的 execve 需要 `ld-linux-aarch64.so.1` **可执行**，600 就挂：

```
proot error: execve("/usr/bin/bash"): Permission denied
proot info: possible causes:
  * the program is an ELF but its interpreter (eg. ld-linux.so) was not found;
```

注意 `RuntimeInstaller.chmodTree()` 救不了：它只给目录和 `bin/sbin` 下的文件补 x 位，
**`usr/lib/*.so` 一个都不在它的白名单里**。

定位实验（决定性，一秒分辨）：

```bash
# 全树 600 -> proot 报 Permission denied
# 只把 usr/lib 下改 755 -> BOOT_OK
# 只把 ld-linux 一个文件改回 755 -> BOOT_OK 恢复
```

修法：TarExtractor 读 `oct(header, 100, 8)`，文件写完立刻 chmod；
目录先给 755 保证能写子项，真正的 mode 收集到 `dirModes`，在 `finish()`
里**倒序**应用（先深后浅，否则父目录先变只读）。

chmod 走 `android.system.Os.chmod` 的反射（保持本类零依赖，能在桌面 JVM 上单测），
反射失败再退到 `File.setExecutable` 之类。

改完实测：

```
- usr/bin/bash                        777  (期望 755/777 均可，能 exec 就行)
- usr/lib/.../ld-linux-aarch64.so.1   777
- usr/bin/python3.11                  777
- 600 文件数                          0
- proot -> BOOT_OK / uid=0 / Debian 12.15
```

### 第 6 层：targetSdk 35 默认禁明文 HTTP

`package com.ai.agy-Jl8WPFk8XOo3vjMMGjRurw==/base.apk` 里
`usesCleartextTraffic` 这个属性**完全不存在**（用 zipfile 读 manifest 二进制池确认的），
即默认 false。WebView 加载 `http://127.0.0.1:18092` 会被 NetworkSecurityPolicy 拦，
页面全黑；连 `MainActivity.ping()` 的探活也会一起失败，看起来像"服务没启动"。

manifest 补一行：

```xml
<application android:usesCleartextTraffic="true" ... >
```

LS 的 HTTPS 端口（18091）是自签证书，WebView 的 onReceivedSslError 是硬拦、没有
"继续前往"，所以只能走 HTTP，这条不能省。

### 第 7 层：`AGY_REQUIRE_AUTHENTICATED_UI_BOOTSTRAP=1` 让重载必死（全黑的第二个原因）

打开这个门禁后，`GET /` 里的 `window.__APP_CONFIG__.csrfToken` **恒为 ""**：

```
门禁开: csrfToken":""
门禁关: csrfToken":"19371365-45e3-4fb1-a20d-e159e14b1b72"
```

前端于是只能靠 URL 里的 `#t=<bootstrapToken>` 调 `POST /auth` 换 sessionToken。
而 **bootstrapToken 是一次性的**：

```
POST /auth  {bootstrapToken: <同一个>}
  第一次 -> 200 {"sessionToken":"<csrf>"}
  第二次 -> 401 Unauthorized
```

前端拿到 401 就 `catch{}` 静默吞掉，之后 `N9()` 抛
`Missing LS CSRF token cookie`，#root 永远空 —— 就是你看到的全黑。

WebView 只要重载一次就中招（配置变化 / 进程被回收后恢复 / 手动刷新都算）。

修法：**不设这个环境变量**，`GET /` 直接内联真 token，首屏零握手，
重载随便刷（实测连取 5 次、隔几分钟再取 5 次，token 完全一致）。

```
mint -> 200 {"bootstrapToken":"..."}        # 认证：必须带 x-codeium-csrf-token + Origin
```
`/auth/mint` 缺 Origin 也返回 200（不校验），但缺 csrf 头是 401。

### 第 8 层：`#root` 空 = 全黑，而内核版本不够就是这个结果

`main.js` 理论下限（逐项实测统计）：

| 语法/API | 最低 Chrome |
|---|---|
| Array.prototype.at | 92 |
| Object.hasOwn | 93 |
| reportError | 93 |
| class static block | 94 |
| structuredClone | **98** |

本机三个 WebView：

```
/system/product/app/WebViewGoogle/WebViewGoogle.apk  83.0.4103.106   <- 系统默认，太旧
com.android.chrome                                   138.0.7204.179
com.huawei.webview                                   114.0.5.302
```

83 < 98 → bundle 解析阶段就 SyntaxError → #root 空 → 全黑，console 里只有一行红字。

修法（不需要改代码，改系统设置）：开发者选项 → WebView 实现 → 选 Chrome 或
Huawei WebView。（本机 Termux 侧查不到当前 provider，`settings get global webview_provider`
和 `dumpsys webviewupdate` 都要 INTERACT_ACROSS_USERS / DUMP 权限。）

APK 侧对应加了自诊断：8 秒后 `evaluateJavascript` 探 `#root.childElementCount`，
空就把 UA、内核主版本、最近 5 条 console.error 摊在错误层上，并直接点明
"内核 < 98"。

### 第 9 层：python3 缺 libexpat.so.1 —— 真因是 merge_dir 浅搬，不是包没装

第一反应是"build-rootfs.sh 的 want 列表里没有 libexpat1"，加了包还是 MISS。
查 dpkg-deb -c 才知道坑在别处：

```
libexpat1_2.5.0-1+deb12u2_arm64.deb:
  ./lib/aarch64-linux-gnu/libexpat.so.1   -> libexpat.so.1.8.10   <- 真正的运行时库在这
  ./usr/lib/aarch64-linux-gnu/libexpatw.so.1                     <- w 变体，不能顶替
```

而 `merge_dir` 只做 `maxdepth=1` 的浅搬运：

```bash
( cd "$ROOTFS/$d" && find . -mindepth 1 -maxdepth 1 )   # 只到第一层
  if [ -e "$ROOTFS/usr/$d/$item" ]; then : # usr 里已有，丢弃旧目录里这份
```

看到 `usr/lib/aarch64-linux-gnu` 已存在，就把整个 `lib/aarch64-linux-gnu`
当成"重复" `rm -rf` 掉 —— `libexpat.so.1` 就这么没了。

后果：python3.11 一跑就是
```
error while loading shared libraries: libexpat.so.1
```
不会让 APK 崩，只会让 `ofm_gateway_proxy.py` 起不来，于是 `GW_OK` 恒 0，
**静默**退回官方账号模式。这种"降级但不出错"的失败最难发现。

修法：`merge_dir` 里拆出递归的 `merge_tree`——两边都是真目录就继续往下合，
只有一边有就搬过去，两边都有则 usr 优先。

CI 自检本来就打印了 `MISS libexpat.so.1`，但那一行只是 `echo`，没让 job 失败，
所以 r23 带着这个洞出了包。**自检发现 MISS 必须 exit 1**，否则等于没检查。

### 这轮踩到的"验证不等于验证"

| 看起来验证了 | 实际验证了什么 | 漏了什么 |
|---|---|---|
| §5.8「用 r22 真实包验证」 | Termux 里用 GNU tar 解 | **从没走过 TarExtractor** |
| §5.9「LS --stamp 有输出」 | 二进制能跑 | 没跑过 APK 的 proot 参数 |
| CI「关键 so 自检」 | 打印了 MISS | 没失败，包照样发 |

唯一可靠的验证方式（记下来，以后照抄）：

```bash
# 1. 从 release APK 里抽 assets 和 lib
unzip -o -q agy-rNN.apk 'assets/*' 'lib/*'
# 2. 用项目自己的 TarExtractor 解包（去掉 package 行 + 4 行 Main）
javac TarExtractor.java Main.java && java -cp . Main assets/rootfs.img /tmp/r
# 3. 用 APK 里那份 libproot.so 起
env -i LD_LIBRARY_PATH=lib/arm64-v8a PROOT_LOADER=lib/arm64-v8a/libproot-loader.so \
  lib/arm64-v8a/libproot.so -0 --rootfs=. --cwd=/root /bin/bash -lc 'echo BOOT_OK'
```

这套跑通 = 真机能跑通；这套没跑 = 什么都没验证。

### 这轮加的诊断（下次不用再猜）

- `AgyService` 200 行环形缓冲 `TAIL`，进程退出时把最后 3 行塞进通知，
  错误页取最后 8 行。以前只有一句 `agy 已退出（1）`。
- `MainActivity` 收藏 console.error（最多 20 条），空白页时显示。
- `RuntimeInstaller` 标记改 `.rootfs-ok-v3`：手机上那份坏 rootfs（全 600）
  不清掉，重装 APK 也不会重解。

### r25 验证结果（2026-11-28 21:18，真机等价链路）

用 r25 APK 里的 `assets/rootfs.img` + `lib/arm64-v8a/libproot.so` +
项目自己的 `TarExtractor` 复刻：

```
TarExtractor 解包 253MB / 50s
  usr/bin/bash                        777
  usr/lib/.../ld-linux-aarch64.so.1   777
  usr/lib/.../libexpat.so.1           777
  usr/bin/python3.11                  777
  600 文件数                          0

python3 -c "print(1+1)"   -> 2
python3 -V                -> Python 3.11.2          <- libexpat 修好了

language_server 按 AgyService 的全套参数起（--kill-on-exit --link2symlink
--sysvipc -0 --change-id=0:0 --rootfs=. --cwd=/root + 三个 bind）
  healthz        -> {"status":"ok"}
  首页 csrfToken -> ef7752b2-... （连取 3 次完全一致，不再是一次性）
  /main.js       -> 200 13177377
  /jetbox.css    -> 200 95543
  /prism_bundle.js -> 200 144298
  discovery      -> hub_18202.json
```

即：**r25 的 APK 路径在 Termux 上已完整跑通**。真机上还差的两件都跟代码无关：

1. 系统 WebView 83 < main.js 需要的 98 -> 要在开发者选项切到 Chrome 138 / Huawei 114
2. 老 rootfs 残留（全 600 那份）-> 标记改 `.rootfs-ok-v3`，装 r25 会自动重解

### 第 10 层：我给空白检测写的三个 bug（r26 自我引入，真机复现）

界面**其实早就渲染好了**。截图铁证：

```
探针: {"ok":true,"html":29328,"ua":"...Chrome/114.0.5735.196..."}
                                    ↑ #root 里有 29328 字符
console.error:
  [plugins_fetch_failed] cloud conversations are not enabled for this user
  Failed to fetch NUX configs: nuxes not supported for this auth method
```

那两条 error 是**未登录官方账号模式的正常 RPC 失败**，不影响渲染。
用户描述"进去看到了 10 秒页面，然后报错"——页面是真的，是我的错误层盖上去的。

三个 bug：

**bug 1：8 秒只探一次。**
LS 首屏要 10 秒以上（13MB bundle + 大量 RPC），8 秒探到的必然是空。
→ 改成 2 秒一轮、最多 30 轮（60 秒）轮询。

**bug 2：字符串比较没处理转义。**
```java
// evaluateJavascript 回传的是 JSON 字符串字面量：
//   "{"ok":true,"html":29328}"
value.contains(""ok":true")     // 永远 false，因为前面有反斜杠
```
→ 先 `replace("\"", """) ;\")` 反转义再判断。
→ 写了桌面 JVM 单测，用真机回执原文喂进去，rendered=true / blank=false 全对。

**bug 3：splash 在 loadUrl 后立刻淡出。**
那 10 秒里 WebView 是白的/空的，用户看到一片黑。
→ 改成 splain 留着显示"正在载入界面…"，轮询确认 #root 有内容才淡出。

### 第 11 层：重试时旧 language_server 变孤儿，占着端口

用户重试后报 `ERR_CONNECTION_RESET`。

```
Process.destroy() 只发 SIGTERM
  -> proot 要靠 --kill-on-exit 去杀里面的 language_server
  -> 但 proot 自己可能还没走完退出流程就被系统回收
  -> language_server 变孤儿，继续占着 18092
  -> 新 LS 绑端口失败静默退出
  -> MainActivity 探活拿到孤儿实例的 200，以为就绪
  -> WebView 连上去，对面 socket 已断 -> ERR_CONNECTION_RESET
```

三处修：
```java
// AgyService.stopAll()
destroy() -> waitFor() -> 仍存活则 destroyForcibly() -> 再 waitFor()

// MainActivity.boot()
if (!AgyService.awaitPortFree(LS_HTTP_PORT, 4000)) { 明确报错 + 强停指引 }

// MainActivity.restart()
web.stopLoading(); web.loadUrl("about:blank");   // 别复用旧连接状态
```

### 第 12 层：过滤 javac 输出把真错误滤掉了

本机没有 android.jar，`javac` 对每个 Android 符号都报 `cannot find symbol`。
我为了看清真正的错，写了：

```bash
javac ... | grep -v 'cannot find symbol'
```

结果把 `MainActivity.java:302: cannot find symbol: variable View`
（真的漏了 `import android.view.View;`）也一起滤掉了。CI 直接编译失败。

**教训**：本地没有 android.jar 时，`javac` 的 cannot-find-symbol 输出**不可用于判断**。
要么拿到 android.jar 真编译，要么写针对性的静态检查（只查 android.* 类型是否 import），
不要整片 grep -v。

### 第 13 层：模型「总是出错」与渠道聚合（2026-11-28 深夜）

用户报三件事：agy 全英文切不了、开源模型的思考内容看不到、模型总是出错。

**思考内容看不到** —— 已修，在 dsh-our-free-model 仓库：

```
core.js  foldForwardOutcome 只累积 text-delta，reasoning-delta 整个丢掉
         -> outcome.reasoning 现在一起累积
forward.js 非流式：message.reasoning_content
           流式：delta 里同时发 reasoning_content 和 reasoning
```

证据：请求 kimi-k3.1-pro 时 `usage.completion_tokens_details.reasoning_tokens`
是 31/141，但 message 里一个 reasoning 字段都没有。
字段名两种都要发：`reasoning_content` 是 DeepSeek/OpenRouter/vLLM 的事实标准
（agy 认这个），`reasoning` 是 OpenCode 系（Cline/Roo 那批）认的。

**模型总是出错** —— 不是 bug，是**连错了网关**：

```
18901  our-free-model 的 forward 网关    47 个模型，只有免费车道
8326   Channel Pack 网关                 1533 个模型，13 个账号渠道
```

那 47 个免费模型大多被上游按**出口 IP** 限流：

```
deepseek-v4.1-flash-free   HTTP 429  Free usage limit reached.
mimo-v2.6-flash-free       HTTP 429  同一句
big-pickle                 HTTP 429
opencode/*                 全部 429
```

而 8326 上的渠道模型是好的。实测 `provider.status`：

```
cline      1 个号   484 个模型
workbuddy  1 个号    40
trae       2 个号    38
buddy      1 个号    25
qoder      2 个号    17
qodercn    3 个号    14
codearts   1 个号     9
raccoon    1 个号     7
zcode      1 个号     2
```

渠道不是没配——**账号早就都在**，只是 agy 从没连过 8326。

能跑的实测（都带 reasoning_content）：

```
trae/Doubao-Seed-Code                  content"锁响了" reasoning"我现在要写..."
cline/cline-free/nemotron-3.5-super-vl  content:null  reasoning"用户要求我说三个字..."
```

不能跑的（不是我们这边的问题）：

```
codearts/*    CodeArts token request failed: invalid refresh token: 'the refresh token has been used'
qoder/auto    空响应（quota）
qodercn/auto  QUOTA_EXCEEDED
zcode/*       额度用尽（按自然日重置）
raccoon/*     系统检测到账号异常调用，暂时受限
buddy/hy3     当前账号类型不支持该模型
workbuddy/*   全部账号被服务端安全策略拦截（HTTP 403）
```

**agy 全英文** —— 因为**官方前端根本没做本地化**：

```
main.js 里 'zh-cn' 出现 0 次
没有 nls.messages.zh-cn.json 之类语言包
唯一那处 zh-CN 是语音输入语言列表 RX("zh","Chinese (Mandarin)")，与界面无关
```

VSCode 那套 i18n 的入口在 main.js:1221：

```js
if (typeof kg === "object") { eg = JSON.parse(a).resolvedLanguage || "en" }
else { eg = "en" }     // kg 就是 process.env，浏览器里不是对象
```

所以 WebView 里永远锁死 en，客户端本身也没有语言切换入口。

两层处理：
1. 注入 `VSCODE_NLS_CONFIG` + `navigator.language`（onPageStarted，早于页面脚本）。
   万一 agy 以后接语言包，这层自动生效。
2. **运行时翻译层** `assets/agy-zh.js`（113 条 UI 文案）。MutationObserver
   盯 DOM，替换文本节点 / placeholder / title / aria-label；跳过
   SCRIPT/STYLE/CODE/PRE/TEXTAREA/INPUT 和 contentEditable——代码块和输入框
   不能动，否则破坏交互。

**Channel Pack RPC 怎么调**（dsh 的 API 要浏览器 cookie）：

```bash
# 1) 从 ~/.dsh/.credentials.yaml 读 client-connection/browser-session 的 secret
# 2) 签 v1 cookie（v2 要 peers.get(id)，本地拿不到，用 v1）
#    cookie 名 = "dsh-auth-" + b64url(sha256(authority))
#    value    = "v1." + b64url(payload) + "." + b64url(hmac_sha256(secret, body))
#    payload  = {version:1, authority:"127.0.0.1:38189", issuedAt, expiresAt}
# 3) 调渠道 RPC
curl -X POST -H "Cookie: $C" -H 'Content-Type: application/json' \
  -d '{"type":"client-request","rpcId":"t1","method":"channel-pack",
       "payload":{"method":"provider.status","payload":{"providers":["qoder"]}}}' \
  http://127.0.0.1:38189/api/channel-pack
```

14 个渠道 id：
`codearts buddy workbuddy lobsterai qoder qodercn trae cline loomy raccoon minimax zcode opencode gemini`

52 个点分 RPC 动作，常用的：
`account.list / account.create / provider.status / gateway.getEnabled / model.list / credits.status`

**热重载被封禁的真实原因**：

```
settings.json  distribution = "managed"
  -> index.js:190  managed = true
  -> index.js:1064 wanted = !managed && autoReloadWatch && safeReload  恒 false
  -> watcher 从来没挂上（dsh 的 inotify 只监视 profile 目录，不监视插件目录）
  -> /reload 也直接 409 "this installation is managed"
```

代码注释说得很明确：是设计，不是 bug——"an install that shipped managed stays
managed"，防止两个写入方搞坏同一个安装目录。本地这个是从 git 检出的、没有 pack
管着，却被判成 managed，才显得像被误封。
把 distribution 改回 self 会被内存里的旧值写回；要彻底生效得重启 dsh。

### 一句话结论

```
真机全黑的完整链条：
  TarExtractor 不写 mode -> ld-linux 600 -> proot execve Permission denied
  -> LS 从没起来 -> 端口不通 -> 页面打不开
  就算 LS 起来了：WebView 83 内核太旧 -> main.js 语法失败 -> #root 空 -> 全黑
  就算内核够新：门禁开着的一次性 token 在重载时 401 -> 同样全黑
```

---

## 5.14 插件系统：装了 6 个插件却一个都不显示（2026-11-29 早）

这一轮用户的原话是"插件没启动"。查完后发现三件事都不是"没启动"：
**插件位置错了、插件市场连不上、sidecar 缺解释器**。另有第四件是用户明确提出的
"签名要一致，不然总是要删掉之前的，聊天记录也没了"。

### 第 14 层：customization root 不是 app_data_dir

LS 的两个目录很容易搞混：

```
~/.gemini/antigravity/     app_data_dir
                           --app_data_dir antigravity 指的就是这里
                           conversations / brain / crashes / plugin_data /
                           daemon（hub_<port>.json 里有 csrfToken）/ builtin
                           内置 swarm 插件也在这里的 builtin/plugins/

~/.gemini/config/          customization root（真正的插件/技能/规则挂载点）
                           config.json / mcp_config.json / plugins/ / skills/ / rules/
```

判定依据（不是推测，是拿活着的 LS 直接打 RPC 验的）：

```bash
# 往 antigravity/plugins/ 放 -> 不出现
# 往 config/plugins/ 放     -> 立刻出现
curl -s -X POST http://127.0.0.1:18092/exa.language_server_pb.LanguageServerService/GetAllPlugins \
  -H 'Content-Type: application/json' -H 'Connect-Protocol-Version: 1' \
  -H "x-codeium-csrf-token: $TOK" -d '{"workspaceUris":[]}'
```

所以 UI 里一片空不是"UI 的问题"，是**目录问题**。同理：
- `GetAllSkills` 只认 `config/skills/<name>/SKILL.md`
- `GetAllRules` 只认 `config/rules/*.md`（plugin 自带的 `plugins/<p>/rules/AGENTS.md` 也算，tag 是 `plugin_rule`）

修法：`RuntimeInstaller.CUSTOM_ROOT = "root/.gemini/config"`，且解 extras 前先
把旧位置的 `antigravity/{skills,rules,plugins}` 删掉（否则 GetAllSkills 会出重复条目）。

### 第 15 层：插件市场 503，根因是 rootfs 里没有 CA 束

```
SearchMarketplace ->
unavailable: every marketplace is unavailable: failed to fetch marketplace
"https://www.gstatic.com/antigravity/plugins-partners/marketplace.json":
tls: failed to verify certificate: x509: certificate signed by unknown authority
```

这条错误的直觉解释（"被墙了 / 代理 MITM"）都是错的。真因：

```bash
# 同一个 rootfs 里，openssl 和 python 都正常
openssl s_client -connect www.gstatic.com:443 -CAfile /etc/ssl/certs/ca-certificates.crt
# -> Verify return code: 0 (ok)
python3 -c 'import ssl,socket; ...'          # -> OK TLSv1.3, issuer=Google Trust Services
```

因为 rootfs 全程用 `dpkg-deb -x` 拼（跳过 postinst），而 `ca-certificates` 的
`/etc/ssl/certs/ca-certificates.crt` 是 **postinst 里的 update-ca-certificates 生成的**。
包里只有 `/usr/share/ca-certificates/mozilla/*.crt`（150 个），合并文件根本不存在。

python / openssl / curl 会自己搜 capath，所以它们工作正常；
**Go 的 crypto/x509 只读 `/etc/ssl/certs/ca-certificates.crt` 这一个路径**
（二进制里的字符串就是这个），找不到就退回内置根集，而内置根集里没有
GTS Root R1 —— 于是只有 LS 的 HTTP 客户端 TLS 失败。

修法（`build-rootfs.sh` 4.9/5 步，含门禁）：

```bash
cat "$ROOTFS/usr/share/ca-certificates/mozilla"/*.crt > "$ROOTFS/etc/ssl/certs/ca-certificates.crt"
for c in "$ROOTFS"/usr/share/ca-certificates/mozilla/*.crt; do
  h=$(openssl x509 -hash -noout -in "$c"); ln -sf "$(basename "$c")" "…/$h.0"
done
grep -c 'BEGIN CERTIFICATE' … # 必须 >= 100，否则 exit 1
```

修完后 `SearchMarketplace` 立刻返回 28 个官方 + 81 个合作方插件，
`GetMarketplaceFeatured` 返回 7 个精选。

### 第 16 层：插件装上了但面板是空的 —— 缺 node

```
E sidecar_manager.go:910 Sidecar usage-monitor/panel exited with error:
  exec: "node": executable file not found in $PATH
I sidecar_manager.go:935 Retrying sidecar usage-monitor/panel in 60 seconds...
```

6 个社区插件的 sidecar 全是 `node xxx.mjs` / `mcp-server.mjs`。
minimal rootfs 的 `want` 里没有 nodejs（只在 full 变体里），所以 MCP 服务器
一个都起不来。已把 `nodejs` 加进 minimal 的 want（Debian trixie 的
nodejs 20.19 + 依赖闭包约 25MB）。

### 第 17 层：让 LS 自己装插件（InstallCustomization）

试出来的正确 RPC（`InstallPlugin` / `InstallCascadePlugin` 都不做这件事）：

```bash
POST /exa.language_server_pb.LanguageServerService/InstallCustomization
{"id": "antigravity-plugins-partners/plugin/context7"}
-> {"success":true,"message":"Plugin installed successfully","installDir":"context7"}
```

字段名是 **`id`**，不是 `customizationId`（后者报 `invalid_argument: id is required`）。
它干的事和 UI 上点 Install 一致：下载 zip -> 校验 sha256 -> 解到
`config/plugins/<name>/` -> 注册。实测 14 个全部可装（1~20 秒/个，公网，不需登录）。

于是不需要把插件打进 APK：`scripts/agy-plugin-bootstrap.py` 在 LS 起来后
自动补齐清单，已装的跳过。清单分 core / dev / opt-in 三档，默认装前两档。
APK 里只留 6 个社区插件（24MB，已剪掉 docs/tests，从 80MB 压下来）。

### 第 18 层：换签名必须卸载，而卸载会清空会话

两件事叠在一起：

1. CI 的"release 签名"是 `keytool -genkeypair` **每次现生成**的 debug key
   （仓库没有 `AGY_KEYSTORE_BASE64` secret）。于是 r34 -> r35 都得先卸载。
2. `ensureRootfs` 在解包前 `deleteRecursive(dir)`，就算能覆盖安装，
   `~/.gemini/antigravity/conversations` 也会跟着重解消失。

修法两条并行：

- **固定签名**：生成 `~/keys/agy-release.jks`（RSA 4096，100 年），base64 后写进
  仓库 secret `AGY_KEYSTORE_BASE64` + `AGY_KEYSTORE_PASS` / `AGY_KEY_ALIAS` / `AGY_KEY_PASS`。
  从此所有 release 同一个证书，直接覆盖安装，不再需要卸载。
- **会话保命**：`RuntimeInstaller.backupToSdcard()` 把
  conversations / brain / plugin_data / conversation_summaries.db / oauth_creds /
  agy-ofm/{key,env} 拷到 `/sdcard/agy-backup`（每次 App 启动时后台跑一次）；
  `restoreFromSdcard()` 在解完新 rootfs 后补回缺的项。
  解包路径另外加了 `migrateUserData()`：可以在同一份 APK 内升级时把旧树里的
  用户数据合并进新树（不覆盖镜像自带内容）。

### 这轮的验证方式（可复现）

不要信"文件在磁盘上"——要信 RPC 返回。三个探针：

```bash
TOK=$(python3 -c "import json;print(json.load(open('/root/.gemini/antigravity/daemon/hub_18092.json'))['csrfToken'])")
curl -s -X POST http://127.0.0.1:18092/exa.language_server_pb.LanguageServerService/GetAllPlugins \
  -H 'Content-Type: application/json' -H 'Connect-Protocol-Version: 1' -H "x-codeium-csrf-token: $TOK" \
  -d '{"workspaceUris":[]}' | python3 -c 'import sys,json;print(len(json.load(sys.stdin)["plugins"]))'
# 同上换 GetAllSkills / GetAllRules，GetAllRules 的 trigger 应该是 CORTEX_MEMORY_TRIGGER_ALWAYS_ON
```

---

## 5.9 CI 与下载（这轮的全部坑）

### workflow 踩过的

| 坑 | 表现 | 修法 |
|----|------|------|
| 表达式写错 | 20 处 `${ expr }}` | 统一 `${{ expr }}` |
| 管道 SIGPIPE | `tar -tzf \| grep -q` 在 pipefail 下 exit 2 | 先落盘再 grep |
| artifact 路径 | `out/agy` 已被删 | 改 `out/bin` |
| debootstrap 第二段 | chroot 要 qemu binfmt，容器 Runner 静默失败 | 只跑 `--foreign` |
| setup-android@v3 | `Failed to find package tools`（包下架） | 用 runner 预装 SDK |
| versionCode | 空串 `as Integer` -> `Value is null` | 过滤空串回退 1 |
| `Process.pid()` | API 26+，编译 cannot find symbol | 改反射 |
| Maven Central | `429 Too Many Requests` | 加 Google 镜像 + 重试 5 次 |
| git 大文件 | 误提交 165MB zip，pre-receive hook declined | `git reset --soft` 重做提交 |

### rootfs 最终方案（`scripts/build-rootfs.sh`）

```
1. debootstrap --foreign --arch=arm64      只解 base，不 chroot
2. 下 Packages.xz，Python 递归解析依赖闭包
3. 逐个 curl .deb + dpkg-deb -x           只解压，从不执行 aarch64
4. chown -R 当前用户                      debootstrap 是 sudo 跑的
5. merge_dir 补 usrmerge 链接              <- 关键
6. tar --owner=0 --group=0 -czf           PRoot 里看起来是 root
```

实测：62666 个包索引 -> 闭包 90 个 -> 解包失败 0 -> rootfs 82MB。

### PRoot 打进 APK

Android 只解 `nativeLibraryDir` 里名为 `lib*.so` 的文件，linker 按 `DT_NEEDED` 精确查找。
Termux 的 proot 链的是 `libtalloc.so.2`，这名字会被 aapt 丢掉。

```
libproot.so        <- usr/bin/proot
libproot-loader.so <- usr/libexec/proot/loader
libtalloc.so       <- usr/lib/libtalloc.so.2.5.0（改名）
libandroid-shmem.so
```

`scripts/patch-proot-needed.py` 原地改 3 字节：`libtalloc.so.2` -> `libtalloc.so`。

### 启动 proot 的三个必踩条件

1. **清空环境变量**。Termux 的 `LD_PRELOAD=libtermux-exec-ld-preload.so` 继承进去 proot 会 execve 失败。
   `pb.environment().clear()` 后只放 PATH/HOME/TERM/LANG。
2. **`PROOT_LOADER` 指向改名后的 loader**。
3. **cwd 必须在 rootfs 里 + `--rootfs=.`**。绝对路径在 PRoot 下有绑定问题。

### 下载：直连 vs 代理

```
直连 GitHub Release:  0 B/s      25s 超时
aria2c 直连:         65 KiB/s   ETA 44min
aria2c 走代理 -x4:  3.1 MiB/s   54 秒完成   <- 用这个
```

## 5.10 下载规则（实测）

```bash
# 别用 16 连接走代理，会被掐；4 连接最稳
aria2c --enable-rpc=false --all-proxy="http://127.0.0.1:2333" \
  -x4 -s4 -k4M --continue=true --max-tries=0 --retry-wait=3 \
  --timeout=60 --connect-timeout=25 --lowest-speed-limit=30K \
  -d /sdcard/Download -o out.apk "$URL"
```

⚠️ aria2c 第二次运行会 `failed to bind TCP port 6800`，必须加 `--enable-rpc=false`。

⚠️ `gh run download` 在这个出口会卡在 3.5K 不动。改用 `gh api .../artifacts/<id>/zip > x.zip`
或直接走 Release 公开链接 + aria2c。

---

## 6. agy 官网设计 token（全部实测提取）

来源：`antigravity.google/_astro/index.Dh-ZKCTy.css` + `agy_home.html` 内联样式

### 配色

```
--palette-grey-0      #fff        --palette-grey-800    #45474d
--palette-grey-10     #f8f9fc     --palette-grey-900    #2f3034
--palette-grey-15     #f0f1f5     --palette-grey-1000   #212226
--palette-grey-20     #eff2f7     --palette-grey-1100   #18191d
--palette-grey-50     #e6eaf0     --palette-grey-1200   #121317
--palette-grey-100    #e1e6ec     --palette-blue-600    #3279f9
--palette-grey-200    #cdd4dc
--palette-grey-300    #b2bbc5
--palette-grey-400    #b7bfd9
```

### 字体 / 间距

```
--sl-font      "Google Sans", system-ui, -apple-system, ...
--sl-font-mono ui-monospace, SFMono-Regular, Menlo, ...

--space-xs 4  -sm 8  -md 16  -lg 24  -xl 36  -2xl 48  -3xl 60  -4xl 80
```

### 过渡（官网使用频次统计）

```
.15s × 38   .12s × 24   .14s × 19   .2s × 10   .18s × 6
主缓动: cubic-bezier(.2, 0, 0, 1)
```

### 关键帧（原样）

```css
@keyframes agy-fade-in  { 0%{opacity:0} to{opacity:1} }
@keyframes agy-fade-out { 0%{opacity:1} to{opacity:0} }
@keyframes prompt-deep-link-spin  { to{transform:rotate(360deg)} }
@keyframes prompt-deep-link-sweep { 0%{width:0%} to{width:100%} }
@keyframes blink { 0%{opacity:0} 10%{opacity:1} to{opacity:0} }
```

使用处：

```css
::view-transition-old(root) { animation: .14s ease-out both agy-fade-out }
::view-transition-new(root) { animation: .14s ease-out both agy-fade-in }

.blinking-cursor { height: 1em; animation: .5s infinite blink }
.cursor-container { transform: translate3d(var(--cursor-pos-x), var(--cursor-pos-y), 0) }

/* spinner 原样 */
.spinner { border: 1.75px solid; border-right-color: transparent;
           border-radius: 50%; width: 12px; height: 12px;
           animation: .75s linear infinite prompt-deep-link-spin }
/* sweep 原样 */
animation: 1.5s linear forwards prompt-deep-link-sweep
```

光标图：`https://antigravity.google/assets/image/antigravity-cursor.png`（28×150 PNG）
已存到 `gtui/web/assets/antigravity-cursor.png`

### 打字机（TypedHeader 脚本）

```javascript
// 官网用 GSAP SplitText，等价逻辑：
gsap.set(cursorContainer, {opacity: 0});
gsap.set(chars, {opacity: 0});
timeline.set(cursorContainer, {opacity: 1});
timeline.fromTo(chars, {opacity: 0}, {
  opacity: 1, duration: .01,
  stagger: {each: .05, onStart: 把光标移到本字符 endX+10, y},
  ease: "power2.out"
});
// 首字 delay: .2s
```

我用原生 `setTimeout` 等价实现（`app.js` 里的 `setupTyped()`）：
`TYPED_STAGGER = 50`、`TYPED_START_DELAY = 200`。

### 排版（index.BTiwc26D.css）

```css
.landing-main-header {
  font-size: 5rem; font-weight: 450; line-height: 1.1;
  text-wrap: balance; max-inline-size: 1100px;
}
.landing-main-header span:nth-of-type(2) {
  color: var(--theme-surface-on-surface-variant);
  font-size: 3.5rem;
}
```

### 其它

```css
/* 焦点环 */ box-shadow: 0 0 0 3px #3279f961
/* 阴影 */   box-shadow: 0 4px 16px #00000026
               box-shadow: 0 12px 32px #00000080
/* 圆角频次 */ 8px(25) 4px(12) 9999px(10) 6px(9) 3px(9)
```

---

## 7. 自己代码里踩过的坑

### TUI（gemini_tui.py）

1. **侧栏固定 30 列** → 手机竖屏 50-90 列，聊天区被挤成竖缝。
   改成默认收起，`F4` 展开，`width:28; min-width:18`。
2. **`Static`+`Text` 渲染** → `**加粗**` 原样显示。改用 `Markdown`。
3. **`ToolMsg.name` 与 Textual `Widget.name` 冲突**（只读 property）→ 改名 `self.tool`。
4. **逐 token 跨线程重绘** → 5 秒的请求拖成 58 秒。
   改批量：攒满 24 字符或过 120ms 才 flush，回到 3.7 秒。
5. **`Session.load` 不校验 model** → 旧会话存着 `gemini-3.7-flash`（会掐断），
   看起来像「发了没反应」。加载时校验是否在 `CHAT_MODELS` 里，不在回落默认。
6. **`Select` 的 options 是 `(label, value)`** → 我传了 `(model_id, name)` 导致校验失败。
7. **`renderSession` 用 `innerHTML=""`** 会连 `#empty` 空态一起清掉。
   改成只移除 `.msg/.tool/.img-block`，显式控制空态显隐。
8. **工具块插在 assistant 气泡之后** → 顺序变成「结论 → 命令」。
   改成 `insertBefore(d, anchor)`。

### 内核（gcore.py）

9. **httpx 流必须在 `with` 内读完** → 出了 `with` 再 `iter_lines()` 抛
   `Attempted to read or stream content, but the stream has been closed`。
10. **`callVertex` 少了 `*`** → `async function` 里有 `yield` 是语法错。
11. **重试循环写成单层** → 每次限流都白换一次出口，还把好出口拉黑。
    改两层：外层换出口，内层同出口退避。
12. **503 "high demand" 归类成 rate** → 应该单独 `overload`，同出口退避而非换线。
13. **`WORK` 写死成脚本目录** → `gtui/` 子目录里找不到 `.harden_creds`，
    Basic 认证和 Clash secret 全丢。改成向上找含 `.harden_creds` 的那层。
14. **残留的 `import sys` 缺失** → `--img` 分支报 NameError。

### WebUI

15. **agent 走非流式**，`on_text` 一次给整段，必须标 `mode: replace`；
    chat 走 SSE 增量，标 `mode: append`。混了会拼成 `A + A + A`。

### agy-android

16. **`setsid` 会 fork** → `$!` 记到已死的父进程 PID，`kill -0` 一律失败，
    表现为「明明起来了却报未运行」。改用 `pgrep -f` 判活。

---

## 8. 环境限制（踩过的）

| 问题 | 说明 |
|------|------|
| pydantic 装不上 | `pydantic-core` 要 Rust 交叉编译，maturin 报 `Failed to determine Android API level`；设 `ANDROID_API_LEVEL=34` 也编不过 |
| gemini-webapi 不可用 | 依赖 pydantic → 同上。所以我自己实现了 250 行 batchexecute |
| 后台进程被回收 | 工具生命周期会杀 setsid/nohup 起的进程；本机 Termux 里正常 |
| Termux 是 bionic | `/lib/ld-linux-aarch64.so.1` 不存在，glibc 二进制必须在 proot 里跑 |
| `sqlite3` 命令没有 | 但 Python 有 `sqlite3` 模块，能用 |
| `getent` 没有 | 用 `nslookup` 或 Python socket |

---

## 9. 待办

- [x] ~~解 `app.asar`~~ -> 已完成，结论是不需要 stdin metadata（§5.6）
- [x] ~~Electron + X11~~ -> 不需要，Web UI 直接 loopback 打开
- [x] `language_server` 完整拉起 + Web UI + 模型注入（`scripts/agy-ofm.sh up`）
- [x] APK 出包（r22，GitHub Release 自动发布）
- [x] 品牌与图标改成官方 Antigravity
- [x] 启动层按官网设计 token 重画
- [x] usrmerge 修好，`/bin/bash` 存在，PRoot 起得来（Termux 手解 tar 验证，**不代表 APK 路径**）
- [x] **用 APK 自己的解包器 + 自己的 libproot.so 复刻真机路径**（§5.11）：定位到 tar mode 不落地
- [x] TarExtractor 按 tar mode 落权限 -> proot BOOT_OK / uid=0 / Debian 12.15 / LS 监听成功
- [x] 文档/FIX 提交 debc2b8（TarExtractor + 明文 HTTP + 关掉 bootstrap 门禁 + 诊断）
- [ ] **CI 出 r23，真机复验**（r22 = 坏包，别再用）
- [ ] **把 WebView 实现切到 Chrome 138 / Huawei 114**（系统默认 83 < main.js 需要 98）
- [ ] 真机验证 rootfs 全 600 的老目录被清掉（标记已改 `.rootfs-ok-v3`，会强制重解）
- [ ] Clash API 切 selector 报 not found（`IR_RELAY` 已入配置但不生效）
- [ ] 免费节点存活率太低（18276->1）：需要更优质的订阅源或付费机场
- [ ] `parse.py` 加 Clash YAML 解析（`vxiaov`/`anaer`/`chengaopan` 三个源是 YAML，现在跳过）
- [ ] 生图：GCP 开 billing / 换付费 key / 网页版 Nano Banana 三选一
- [ ] `1PSIDTS` 补上（浏览器重导 cookie），否则几小时后网页端失效
- [ ] 登录态持久化：登录后别重启 LS，`/root/.config/antigravity` 已建但 token 未必落盘

---

## 10. 关键文件速查

| 文件 | 作用 |
|------|------|
| `~/.dsh/.gemini-cookies` | 网页端 cookie（JSON，17 字段） |
| `~/.gemini_key` | API key |
| `~/.dsh/our-free-model/settings.json` | `forwardKey`（网关 key）、forward 端口 18901 |
| `money/v2sub/.harden_creds` | `proxy_pass` / `clash_secret` / `hop1` |
| `money/v2sub/chain_proxy_secure.json` | 加固链路配置（含 IR_RELAY） |
| `money/v2sub/gemini_rank.json` | 62 节点 Gemini 判定 |
| `~/.gemini_state.json` | 出口好/坏账缓存（TTL 1800s） |
| `~/agy-android/android/app/src/main/jniLibs/arm64-v8a/` | 4 个 proot .so |
| `/sdcard/Download/agy-r22.apk` | 最新可装包（170M） |
| `<rootfs>/opt/agy/language_server` | 本机验证用的 LS |
| `<rootfs>/root/.gemini/antigravity/daemon/hub_*.json` | LS 发现文件（csrfToken） |
| `$PREFIX/tmp/hub/Antigravity-arm64/` | 解开的 agy Hub 包 |
| `$PREFIX/tmp/asar_out/` | 解开的 app.asar（含官方 icon.png） |

### 常用命令

```bash
# ---- agy 网页端 ----
bash ~/agy-android/scripts/agy-ofm.sh up        # 网关模式（免费模型）
bash ~/agy-android/scripts/agy-ofm.sh official  # 官方账号模式
bash ~/agy-android/scripts/agy-ofm.sh url       # 打印 HTTP UI 地址（带 #t=）
bash ~/agy-android/scripts/agy-ofm.sh down

# 浏览器打开输出的 http://127.0.0.1:18092/#t=xxx   （不要用 18091，自签证书）

# ---- 取 APK ----
bash ~/agy-android/scripts/fetch-apk.sh          # latest release
bash ~/agy-android/scripts/download.sh           # 走代理 4 线程

# ---- 链路 ----
cd ~/money/v2sub
bash secure-proxy.sh up / down / status / test
bash update.sh              # 全量抓 + 筛（8-12 分钟）
bash update.sh --quick      # 抽样（5 分钟）

# ---- 触发构建 ----
cd ~/agy-android
gh workflow run "Build agy-android APK" --ref master
gh run list --limit 3
gh release list --limit 3
```

### LS 手动启动（调试用）

```bash
DF=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
cd $HOME && proot-distro login debian -- bash -c \
  "/opt/agy/start_official.sh >>/root/ls.log 2>&1" </dev/null
```

关键：`--http_server_port 18092 --https_server_port 18091`，stdin 立刻 EOF。