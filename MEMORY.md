# MEMORY — v2sub / gtui / agy-android

写入时间：2026-11-28

---

## 0. 一句话现状

Gemini **网页端反代已跑通**（用用户 cookie，不烧 API 配额）；
agy 官方 `language_server` 二进制**已确认可在 proot 内运行**，但卡在启动 metadata 的 protobuf 内容上；
agy-android GitHub Actions 工程骨架完成，未首次构建。

---

## 1. 项目位置

```
~/money/v2sub/                    原链式代理项目（sing-box + 出口评级）
  secure-proxy.sh                 加固链路管理（up/down/status/test/uris）
  gen_harden.py                   生成 chain_proxy_secure.json
  .harden_creds                   凭据（proxy_pass / clash_secret / hop1）
  gemini_rank.json                62 节点逐个实测的 Gemini 判定结果

  gcore                           TUI 入口（bash）
  gweb                            WebUI 管理（bash）
  gtui/
    gcore.py                      客户端内核
    gagent.py                     工具执行层（5 个工具）
    gemini_tui.py                 Textual TUI
    gweb.py                       aiohttp 后端 + SSE
    gweb_gemini.py                网页端反代（batchexecute 协议）
    web/{index.html,app.css,app.js,assets/antigravity-cursor.png}
    README.md

~/agy-android/                    Android 一体化 APK 工程（22 文件）
  .github/workflows/build-apk.yml 三阶段：rootfs → agy → apk
  android/app/src/main/java/com/ai/agy/
    MainActivity.java             WebView 宿主
    AgyService.java               前台服务 + PRoot
    RuntimeInstaller.java         流式解 rootfs
    TarExtractor.java             自写 tar 解析器（已实测通过）
    Payload.java                  注入 agy/WebUI 到 rootfs
  scripts/{build-local.sh,entrypoint.sh,patch-gweb.py}

~/apps 临时产物：
  $PREFIX/tmp/hub/Antigravity-arm64/   解开的 agy Hub 包（198MB）
  $PREFIX/tmp/stream_ok.txt            网页端成功响应样本（34KB，解析参考）
```

---

## 2. 网络链路（已定型）

```
Termux → sing-box :2333 (mixed + Basic yg:<proxy_pass>)
       → HOP1  202.50.253.90:19999  shadowsocks aes-256-gcm
       → EXIT_* 组（urltest 自动选组内最快）
       → Google
Control: Clash API 127.0.0.1:9097  Bearer <clash_secret>
         PUT /proxies/POLICY {"name":"EXIT_US"}
```

### 出口实测（2026-11-28）

| 出口 | Gemini API | Gemini 网页端 |
|------|-----------|--------------|
| EXIT_AT (152.53.1.57) | ✅ 唯一稳定 | ❌ 1060 地区不支持 |
| EXIT_US | ❌ User location not supported | ✅ 必须用它 |
| EXIT_TW / EXIT_NL / EXIT_XX | ❌ TLS 就断 | ❌ |

**关键结论**：API 线和网页端需要**不同出口**。
- `gcore.py` 的 `EXIT_ORDER` 把 EXIT_AT 排第一
- `gweb_gemini.py` 的 `WEB_EXIT = "EXIT_US"`，每次 `send()` 前调 `lock_egress()` 对齐

### 流量掉的真实原因（用户原问题）

不是 v2rayNG 设置问题，是 `gen_harden.py` 注释里写的自环：

> 手机开着 VPN(TUN) 时，默认路由指向 tun，Termux 去第一跳的包会被 VPN 再抓回去
> → 自环 → 每秒几十兆空转、全部超时。

`secure-proxy.sh up` 会检测上行网卡并强制绑定（本次是 `rmnet0`）。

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

## 5.5 agy-android 工程改动（2026-11-28）

### workflow 原来整份是坏的

`.github/workflows/build-apk.yml` 里所有 GitHub 表达式都被写成了
`${ expr }}`（少一个 `{`、多一个 `}`），20 处全错。GitHub 会原样当字符串，
`if [ -z "${ inputs.agy_version }}" ]` 这种永远非空/永远先报错。
已用脚本统一修成 `${{ expr }}`，顺带修了 `VC="${ VC_IN:-$RUN_NUM }}"` 这种
shell 默认值被误伤的行。现在 `yaml.safe_load` 通过。

### Fetch agy CLI 换成拉 Hub 包

原来是去 `edgedl.me.gvt1.com` 猜三个不存在的 tar 名（`Antigravity CLI.tar.gz` 之类）。
改成官方 Hub 包：

```
https://storage.googleapis.com/antigravity-public/antigravity-hub/${VER}/linux-arm/Antigravity.tar.gz
```

并且加了一道校验：

```bash
tar -tzf out/agy.tar.gz | grep -q 'resources/bin/language_server' || exit 1
```

不满足直接 fail，免得又拉到只有 Electron 壳的包。
解包后只保留 `out/bin/language_server`（222MB），Electron 那 220MB 和 locales 全丢。

### Payload.java 双路线

按 assets 里有没有 `language_server` 自动分流：

| 情况 | 行为 |
|------|------|
| 有 `language_server` | 写 `/usr/local/bin/language_server` + `/root/agy-ofm/start.sh`，entryCommand = `exec /root/agy-ofm/start.sh` |
| 没有 | 老路线，注入 `/root/gtui`，跑 `gweb.py --port 18960` |

`start.sh` 由 Java 生成（`Payload.startScript()`），内容就是本机验证过的那套：
先起 `ofm_gateway_proxy.py`，再 exec language_server，stdin 直接 `< /dev/null`。

`AgyService` 补了三个常量并透传进 proot env：

```java
LS_PORT = 18091
OFM_PORT = 18950
OFM_UPSTREAM = "http://127.0.0.1:18901"
```


### 登录态为什么不落盘（2026-11-28 补充）

`language_server` 每次启动都打：

```
Using file-based secret storage at /root/.config/antigravity/plugin-secrets.json
```

但 proot 的 `/root/.config` **从来不会被创建**。
`auth_store.go` 只 log 路径不 mkdir，写失败就静默 fallback 到内存，
所以每次重启 LS 都是 `error getting token source: You are not logged into Antigravity.`。

手动建目录即可：

```bash
mkdir -p /root/.config/antigravity
```

然后重新在 Web UI 登录一次，token 才会落 `plugin-secrets.json` 并在重启后仍在。

### `agy-ofm.sh` 的两个模式

```bash
bash scripts/agy-ofm.sh up        # 联网关（our-free-model，免费模型）
bash scripts/agy-ofm.sh official  # 官方账号模式（不设 AGY_LLM_GATEWAY_*）
bash scripts/agy-ofm.sh url       # 只打当前 UI URL
bash scripts/agy-ofm.sh down
```

`official` 分支关键是**把 `AGY_LLM_GATEWAY_*` 全部 unset**，否则 LS 即使登录了
也会优先走网关目录，模型列表里看不到 Gemini。
### 当前跑着的实例（2026-11-28 14:47）

```
LS pid 25607   -> http://127.0.0.1:41519/   https://127.0.0.1:18091/
网关代理 pid    -> 127.0.0.1:18950 -> our-free-model 18901
```

`/root/.config/antigravity` 已建好，但 **旧的登录态在之前那些重启里已经丢了**，
需要在当前这个 UI 里重新登录一次才会落盘。登录完不要 pkill，否则又没。

另一个坑：`bash scripts/agy-ofm.sh official` 里用的是子 shell 后台 `( ... & )`，
作业结束会被回收。想常驻就用后台作业/前台终端跑，别用那个函数的进程管理。
### 还没做

- 没在真机/CI 跑过一次完整构建，只做了静态校验（YAML 合法、Java 逻辑自洽）
- APK 内 18901 上游需要用户自己在 Termux 起 our-free-model；没内嵌
- 222MB 二进制进 assets 会让 APK 超过 250MB，Gradle 里得开
  `android.bundle.enableUncompressedNativeLibs=false` 或走 split APK
---


---

## 5.6 证书问题与 CI 构建（2026-11-28 续）

### 「证书不安全」的真正原因

`language_server` 开两个端口：

```
https_server_port  自签证书 -> WebView 直接 onReceivedSslError 硬拦，没有「继续前往」按钮
http_server_port   同一份 UI -> 完全够用
```

所以 APK 侧不该用 HTTPS。`--http_server_port 18092` 固定下来，
WebView 打开 `http://127.0.0.1:18092/#t=<bootstrapToken>`。

实测 18092 上：

```
/                       200   3950 字节（index.html）
/main.js                200   13177377 字节  <- 真正的界面在这
/jetbox.css             200   95543
/compiled_tailwind.css  200   399119
/auth/mint  POST  x-codeium-csrf-token -> {"bootstrapToken":"..."}
/auth       POST  {"bootstrapToken":"..."} -> {"sessionToken":"..."}
```

**认证必须带 Origin 头**，否则 `/auth` 直接 `Forbidden Origin`：

```bash
curl -X POST http://127.0.0.1:18092/auth \
  -H "Content-Type: application/json" \
  -H "Origin: http://127.0.0.1:18092" \
  -d '{"bootstrapToken":"<T>"}'
# -> {"sessionToken":"<csrf>"}
```

拿到 sessionToken 之后所有 RPC 用它当 `x-codeium-csrf-token`。

### 功能与原版一致吗

Web UI 就是 Electron 窗口里加载的那一份（`/main.js` 13MB，从二进制内嵌 assets 发出）。
Electron 专属能力只有 10 处 `window.agy*` 桥接，都是浏览器视图相关：

```
window.agyBrowserSetInspectMode / SetCommentAnchors / ClearSelection
window.agyBrowserScrollToCommentAnchor / SelectionWatcherInstalled
window.agyComputerPreview
```

这些在 Web 模式下前端已经做了存在性判断（`window.agyXxx ? ... : false`），
缺失只是「浏览器检查器 / 评论锚点」不可用，对话、agent、文件、终端、skill 全部照常。

### CI 从全是坑到能出包

`build-apk.yml` 依次踩了这些：

| 坑 | 表现 | 修法 |
|----|------|------|
| 表达式写错 | 20 处 `${ expr }}` | 统一成 `${{ expr }}` |
| tar 管道 | `tar -tzf ... | grep -q` 在 pipefail 下 SIGPIPE，整步 exit 2 | 先落盘再 grep |
| artifact 路径 | `out/agy` 已被删 | 改成 `out/bin` |
| debootstrap | 第二段 chroot 要 qemu binfmt，容器 Runner 里静默失败 | 见下 |
| setup-android@v3 | Failed to find package tools（包已下架） | 用 runner 预装 SDK |
| versionCode | 空串 as Integer -> Value is null | 过滤空串回退 1 |
| Process.pid() | API 26+，编译期 cannot find symbol | 改反射 |

**rootfs 最终方案**（`scripts/build-rootfs.sh`）：

```
1. debootstrap --foreign --arch=arm64   只解 base，不 chroot
2. 下载 Packages.xz，自己解析依赖闭包（Python 递归 Depends/Pre-Depends）
3. 逐个 curl .deb + dpkg-deb -x        从不执行任何 aarch64 二进制
4. chown -R 当前用户                   debootstrap 是 sudo 跑的
5. tar --owner=0 --group=0 -czf        PRoot 里看起来是 root
```

实测：62666 个包索引 -> 闭包 90 个 -> 解包 90 个失败 0，rootfs 82MB (tar.gz)。

### PRoot 打进 APK 的关键

Android 只解 `nativeLibraryDir` 里名字形如 `lib*.so` 的文件，
而且 linker 按 `DT_NEEDED` 精确查找。Termux 的 proot 链的是 `libtalloc.so.2`，
这个名字会被 aapt 丢掉。

```
libproot.so        <- usr/bin/proot
libproot-loader.so <- usr/libexec/proot/loader
libtalloc.so       <- usr/lib/libtalloc.so.2.5.0（改名）
libandroid-shmem.so
```

并且把 `libproot.so` 里的 `DT_NEEDED` 字节串 `libtalloc.so.2` 改成 `libtalloc.so`
（`scripts/patch-proot-needed.py`，原地 3 字节替换，不改 ELF 结构）。

### 启动 proot 的三个必踩条件

1. **清空环境变量**。Termux 里有 `LD_PRELOAD=libtermux-exec-ld-preload.so`，
   继承进去 proot 会 execve 失败。`pb.environment().clear()` 后只放 PATH/HOME/TERM/LANG。
2. **`PROOT_LOADER` 指向改名后的 loader**，否则 proot 找 `/.../libexec/proot/loader` 找不到。
3. **cwd 必须在 rootfs 里** + `--rootfs=.`。用绝对路径在 PRoot 下有绑定问题。

### CI 产物

```
run 46125711165 全绿
  rootfs           84321236 字节
  agy-cli          86171645 字节  (language_server 213MB 压缩后)
  agy-android-apk 172430662 字节 -> app-release.apk
```

assets 里放的是：

```
language_server      213M
rootfs.tar.gz         82M
ofm_gateway_proxy.py
agy.version
```

### 下载 artifact 的坑

`gh run download` 在这个出口下会卡住不动（一直 3.5K）。
改用 `gh api .../artifacts/<id>/zip > dl/apk.zip` 能流式落盘，速度仍受出口限制。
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

## 9. 常用命令

```bash
cd ~/money/v2sub

# 链路
bash secure-proxy.sh up          # 起（幂等）
bash secure-proxy.sh status      # 状态
bash secure-proxy.sh test        # 端到端验收

# TUI
./gcore                          # 交互
./gcore "问题"                    # 一问一答
./gcore --img "提示词"             # 生图
./gcore --egress                 # 查出口
./gcore --web-health             # 查网页 cookie
./gcore --models                 # 列模型

# WebUI
./gweb start && ./gweb open
./gweb status / log / stop
# http://127.0.0.1:18960

# agy language_server 测试
DF=/data/data/com.termux/files/usr/var/lib/proot-distro/containers/debian/rootfs
proot-distro login debian -- /opt/agy/language_server --help
proot-distro login debian -- bash -c \
  "( cat /opt/agy/meta_c.bin; sleep 90 ) | \
   /opt/agy/language_server --headless --http_server_port=18091 \
     --gemini_dir=/root/.gemini --disable_telemetry"
```

---

## 10. 待办

- [x] ~~解 `app.asar`~~ → 已完成，结论是**不需要** stdin metadata（详见 §5）
- [x] ~~Electron + X11~~ → 不需要，Web UI 直接 loopback 打开
- [x] `language_server` 完整拉起 + Web UI + 模型注入（`scripts/agy-ofm.sh up`）
- [ ] agy-android workflow 首次真实构建（`Fetch agy CLI` 那步要改成从 Hub 包里抽 `language_server`）
- [ ] 生图：GCP 开 billing / 换付费 key / 网页版 Nano Banana 三选一
- [ ] `1PSIDTS` 补上（浏览器重导 cookie），否则几小时后网页端会失效
- [ ] OpenCode 系免费通道 429：换出口 lane 或等 23:59Z 配额窗口关闭
- [ ] 登录态持久化：登录后别重启 LS，或把 token 挪进 proot 的持久 app_data_dir

---

## 11. 关键文件速查

| 文件 | 作用 |
|------|------|
| `~/.dsh/.gemini-cookies` | 网页端 cookie（JSON，17 字段） |
| `~/.gemini_key` | API key |
| `money/v2sub/.harden_creds` | `proxy_pass` / `clash_secret` / `hop1` |
| `money/v2sub/chain_proxy_secure.json` | 加固链路配置 |
| `money/v2sub/gemini_rank.json` | 62 节点 Gemini 判定 |
| `~/.gemini_state.json` | 出口好/坏账缓存（TTL 1800s） |
| `~/.gemini_tui/sessions/*.json` | TUI 会话 |
| `$PREFIX/tmp/hub/Antigravity-arm64/` | 解开的 agy Hub 包 |
| `$PREFIX/tmp/stream_ok.txt` | 网页端成功响应样本 |
| `$PREFIX/tmp/meta_c.bin` | 能过 unmarshal 的 metadata 帧 |