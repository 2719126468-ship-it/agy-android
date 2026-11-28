# agy-android

把 Google Antigravity CLI（agy）装进 Android 的一体化 APK。

结构参照 [codex-desktop-android](https://github.com/2719126468-ship-it/codex-desktop-android)：
PRoot 提供 Debian arm64 用户空间，Android 侧用 WebView 加载本地 WebUI。

---

## 架构

```
┌─────────────────────────────────────────────┐
│ Android APK                                 │
│                                             │
│  MainActivity (WebView)                     │
│      ↓ http://127.0.0.1:18960               │
│  AgyService (前台服务)                       │
│      ↓ PRoot                                │
│  ┌────────────────────────────────────┐     │
│  │ Debian bookworm arm64 rootfs       │     │
│  │  /usr/local/bin/agy                │     │
│  │  /root/gtui/{gweb,gcore,gagent}.py │     │
│  │  /root/gtui/web/  (前端)            │     │
│  └────────────────────────────────────┘     │
│      ↓ 本机 sing-box :2333                  │
│  EXIT_AT → Google                           │
└─────────────────────────────────────────────┘
```

**为什么用 WebView 而不是原生 UI**：前端已经是完整的 HTML/CSS/JS，
原生重写等于同一套 UI 做两遍，以后改 UI 要改两处。

**为什么 rootfs 和 agy 分开打**：rootfs 构建要 20 分钟（debootstrap + chroot），
而 agy 版本更新频繁。分开之后改 agy 只重跑 APK job，rootfs 走 Actions 缓存。

---

## 构建

### GitHub Actions（推荐）

Actions → **Build agy-android APK** → Run workflow

| 输入 | 说明 |
|------|------|
| `agy_version` | 留空 = 自动取官网当前 stable 版本号 |
| `rootfs_variant` | `minimal`（~180MB）/ `full`（~900MB，带编译工具链） |
| `version_code` | 留空 = 用 run number |

三个 job 串行：`rootfs`（debootstrap）→ `agy`（取 CLI）→ `apk`（打包签名）。

产物：Actions artifact `agy-android-apk`，或 Release 里的 `v<code>`。

签名：仓库 Secrets 配 `AGY_KEYSTORE_BASE64` / `AGY_KEYSTORE_PASS` / 
`AGY_KEY_ALIAS` / `AGY_KEY_PASS`；没配就用 debug 签名
（能装，但升级要卸载重装）。

### 本地（Termux）

```bash
# 需要 jdk-17 + gradle + android-sdk
pkg install openjdk-17 gradle

# rootfs 得从 Actions 产物拿（debootstrap 在 Termux 上跑不动）
cp <artifact>/rootfs.tar.gz android/app/src/main/assets/

bash scripts/build-local.sh
```

---

## 安装前必做

开发者选项 → **停止限制子进程**

不开这个，agent 跑命令创建的子进程会被系统当成 phantom process 杀掉，
表现为「命令执行到一半没了」。没有这个开关就用 adb：

```bash
device_config set_sync_disabled_for_tests persistent
device_config put activity_manager max_phantom_processes 999999999
```

另外要给「所有文件访问权限」（读写 /sdcard 上的项目）。

---

## 网络

APK 不管代理，它假设你本机已经有 sing-box 在 `127.0.0.1:2333` 提供出口。
`scripts/entrypoint.sh` 会把 `GEMINI_PROXY=http://127.0.0.1:2333` 传进去。

如果 PRoot 里访问不到宿主端口（Android network namespace 限制），
把 sing-box 也搬进 rootfs，或者让 sing-box 监听 `0.0.0.0`。

---

## 文件

```
.github/workflows/build-apk.yml   三阶段构建
android/                          Gradle 工程
  app/src/main/java/com/ai/agy/
    MainActivity.java             WebView 宿主 + 首次启动解压
    AgyService.java               前台服务，PRoot 起运行时
    RuntimeInstaller.java         解 rootfs（流式，不占内存）
    TarExtractor.java             自写最小 tar 解析器（省依赖）
    Payload.java                  把 agy/WebUI 注入 rootfs
scripts/
  build-local.sh                  Termux 本地构建
  entrypoint.sh                   rootfs 内入口
  patch-gweb.py                   给 gweb.py 加 --host/--port
```

---

## 已知限制

- **agy CLI 未验证**：workflow 尝试从官网 download 页推路径取包，
  但官方没公开 CLI 的独立下载地址（只有 IDE 包 193MB）。
  第一次跑 Actions 时看 `Fetch agy CLI` 那步日志，确认拿到什么。
  拿不到就先只打 rootfs + 自研 WebUI（功能等价，见 gtui/）。
- **PRoot 性能**：比原生慢 10-30%，跑编译会明显。日常对话够用。
- **首次启动慢**：解 600MB rootfs 约 1-2 分钟，有进度提示。
