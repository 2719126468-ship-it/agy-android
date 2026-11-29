package com.ai.agy;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Antigravity for Android 主界面。
 *
 * 界面分两层：
 *   1. WebView 加载 language_server 自带的 Web UI —— 就是桌面版 Electron
 *      窗口里那一份（/main.js 13MB，流式输出、动效、交互全在里面，不是复刻）。
 *   2. SplashView 是 Android 外壳自己的启动/错误层，按官网设计 token 画。
 *
 * 为什么走 HTTP 而不是 HTTPS：
 *   language_server 的 HTTPS 端口用自签证书，WebView 的
 *   onReceivedSslError 是硬拦，没有「继续前往」，表现就是「证书不安全」。
 *   HTTP 端口发的是同一份 UI，功能完全一致，直接用它。
 */
public class MainActivity extends Activity {
    private static final String TAG = "agy";
    private static final int REQ_STORAGE = 1001;

    private FrameLayout root;
    private WebView web;
    private SplashView splash;

    /**
     * 页面里报过的 JS 错误（最多 20 条）。
     *
     * WebView 里抛异常不会让 App 崩，表现就是 #root 空白一片——
     * 所谓"全黑"。把 console.error / onConsoleMessage 收起来，
     * 空白页时直接显示在错误层里，否则只能靠猜。
     */
    private final java.util.ArrayDeque<String> jsErrors =
            new java.util.ArrayDeque<String>();

    /**
     * 让 LS 的 Web UI 说中文。
     *
     * agy 的界面是 VSCode 那套 i18n：语言来自全局对象
     *   VSCODE_NLS_CONFIG = {"locale":"zh-cn","resolvedLanguage":"zh-cn"}
     * main.js 里的判定是
     *   if (typeof kg === "object") { ... eg = JSON.parse(a).resolvedLanguage || "en" }
     *   else { ...; eg = "en" }
     * kg 是 process.env —— 浏览器里不是对象，所以永远落到 "en"，界面锁死英文，
     * 而且客户端本身没有语言切换入口（EGE Settings 里也没有这一项）。
     *
     * 所以在页面脚本执行前把这个全局塞进去。同时给 navigator.language 造一份
     * 一致的值，避免前端别处读到的语言和 NLS 配置打架。
     */
    /** 中文翻译层脚本（assets/agy-zh.js），首次用时读入并缓存。 */
    private String zhScript;

    private String zhScript() {
        if (zhScript != null) return zhScript;
        zhScript = asset("agy-zh.js");
        return zhScript;
    }

    /** 读一个小的文本 asset；读不到返回空串（不抛，缺文件不该让启动失败）。 */
    private String asset(String name) {
        try (java.io.InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            Log.w(TAG, "asset missing: " + name + " (" + e.getMessage() + ")");
            return "";
        }
    }

    private static final String NLS_SETUP_JS =
            "(function(){try{"
            + "var cfg={locale:'zh-cn',resolvedLanguage:'zh-cn',availableLanguages:[{locale:'en',languageName:'English',localizedLanguageName:'English'},{locale:'zh-cn',languageName:'Chinese',localizedLanguageName:'中文(简体)'}],defaultLanguage:true};"
            + "window.VSCODE_NLS_CONFIG=JSON.stringify(cfg);"
            + "try{Object.defineProperty(navigator,'language',{get:function(){return 'zh-CN'},configurable:true});}catch(e){}"
            + "try{Object.defineProperty(navigator,'languages',{get:function(){return ['zh-CN','zh','en']},configurable:true});}catch(e){}"
            + "}catch(e){}})()";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);

        root = new FrameLayout(this);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);      // 前端用 localStorage 存 sessionToken
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            s.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
        web.setBackgroundColor(SplashView.BG);
        // Accept-Language 决定 LS 的本地化资源挑哪个语言包（日期/数字格式、
        // 部分 UI 文案走它，和 VSCODE_NLS_CONFIG 是两条独立通道，都要给）。
        //
        // 注意：WebSettings.setAcceptLanguage 是 API 30 才有的方法，
        // 而 minSdk 是 29，直接调会在 29 上 NoSuchMethodError、在编译期
        // 就报 cannot find symbol（本地 javac 因为没 android.jar 漏掉了这个错，
        // CI 直接卡在 compileReleaseJavaWithJavac）。所以走反射并吞掉异常：
        // 拿不到就算了，NLS 注入那条路仍然生效。
        try {
            android.webkit.WebSettings.class
                    .getMethod("setAcceptLanguage", String.class)
                    .invoke(web.getSettings(), "zh-CN,zh;q=0.9,en;q=0.5");
        } catch (Throwable ignored) {
            // API 29：没有这个方法，语言靠 NLS_SETUP_JS 覆盖
        }
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(v, url, favicon);
                // 中文界面：onPageStarted 早于页面脚本执行，这里注入
                // VSCODE_NLS_CONFIG，main.js 读到的就是 zh-cn。
                v.evaluateJavascript(NLS_SETUP_JS, null);
                // agy 前端本身没有中文文案（main.js 里 zh-cn 出现 0 次），
                // 所以再挂一层运行时翻译：MutationObserver 盯着 DOM，
                // 把已知的英文 UI 文案换成中文，跳过 code/pre/输入框。
                String zh = zhScript();
                if (!zh.isEmpty()) {
                    v.evaluateJavascript(zh, null);
                }
                // 可用模型清单（实测筛过的 44 个：trae 34 + free 10）。
                // 暴露成 window.__agyModels，前端或调试时可直接引用。
                String models = asset("agy-models.js");
                if (!models.isEmpty()) {
                    v.evaluateJavascript(models, null);
                }
                // 自定义/市场页降级：那页依赖 http://jetski/（Google 内网，
                // marketplace 默认值就是 "google3"），手机上解析不了，
                // 只会一直转圈然后报 Failed to load marketplace bundles。
                // 换成一句能看懂的中文说明，别让人以为是自己网络坏了。
                String jetski = asset("agy-jetski.js");
                if (!jetski.isEmpty()) {
                    v.evaluateJavascript(jetski, null);
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String host = u.getHost();
                if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                    return false;
                }
                // Google 登录等外链交给系统浏览器
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                String line = m.message() + " @" + m.lineNumber();
                Log.d(TAG, "console: " + line);
                // ERROR 级别才收：warning 里噪音太多（CSP/字体/预连接）
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    synchronized (jsErrors) {
                        jsErrors.addLast(line.length() > 300 ? line.substring(0, 300) : line);
                        while (jsErrors.size() > 20) jsErrors.removeFirst();
                    }
                }
                return true;
            }
        });

        // ── 中文界面 ──────────────────────────────────────────────────────
        // LS 的 Web UI 是 VSCode 那一套 i18n：语言取自
        //   globalThis.VSCODE_NLS_CONFIG = {"locale":"zh-cn","resolvedLanguage":"zh-cn"}
        // main.js 里那段是
        //   if (typeof kg === "object") { ... eg = JSON.parse(a).resolvedLanguage || "en" }
        //   else ... eg = "en"        ← kg 就是 process.env
        // WebView 里没有进程环境，kg 不是对象，于是永远落到 "en"，界面锁死英文。
        // 这里在文档开始前先把这个全局塞进去，bundle 读到的就是 zh-cn。
        //
        // 另外 Accept-Language 也换成 zh-CN：LS 的部分本地化资源
        // （日期/数字格式、以及按 Accept-Language 选的语言包）走的是它。
        splash = new SplashView(this);

        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        root.addView(splash, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        ensureStoragePermission();
        boot();
    }

    /** MANAGE_EXTERNAL_STORAGE 要用户手动给，走一次跳转。 */
    private void ensureStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivityForResult(i, REQ_STORAGE);
                } catch (Exception e) {
                    Log.w(TAG, "can not open all-files settings", e);
                }
            }
        }
    }

    private void boot() {
        new Thread(() -> {
            try {
                splash.setStatus("正在准备运行环境");
                RuntimeInstaller.ensureRootfs(this, splash::setStatus);

                splash.setStatus("正在启动");
                AgyService.clearTail();

                // 先确认端口空着。上一次的 language_server 可能变成孤儿
                // （proot 被回收但里面的进程还活着），不查就启动的话新 LS
                // 会静默绑端口失败，用户看到的是"重试后连接被重置"。
                if (!AgyService.awaitPortFree(AgyService.LS_HTTP_PORT, 4000)) {
                    splash.showError(
                            "端口 " + AgyService.LS_HTTP_PORT + " 还被上一次的进程占着。",
                            "上一个 language_server 没退干净。\n"
                                    + "做法：到系统设置 → 应用 → Antigravity → 强行停止，再打开。\n"
                                    + "（或用 Termux 跑 pkill -f language_server）",
                            this::restart);
                    return;
                }

                Intent svc = new Intent(this, AgyService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }

                String base = "http://127.0.0.1:" + AgyService.LS_HTTP_PORT;
                boolean up = false;
                for (int i = 0; i < 180; i++) {
                    if (ping(base + "/")) { up = true; break; }
                    if (i % 4 == 0) splash.setStatus("正在启动 " + (i + 1) + "s");
                    Thread.sleep(1000);
                }
                if (!up) {
                    // 带出运行时尾巴：真正的死因（proot execve / 缺库 / 脚本语法）
                    // 都在里面，比一句"端口没起来"有用得多。
                    String t = AgyService.tail(8);
                    splash.showError(
                            "本地服务没有在 " + AgyService.LS_HTTP_PORT + " 端口起来。",
                            (t.isEmpty()
                                    ? "运行时没有任何输出——进程可能被系统直接杀掉了。\n"
                                    + "开发者选项里打开「停止限制子进程」后重试。"
                                    : "运行时最后输出：\n" + t),
                            this::restart);
                    return;
                }

                // 端口 200 不等于「我们的 LS 起来了」——可能是 Termux 里
                // 另一个实例占着同一端口。用 csrfToken 是否内联来判别。
                String bad = AgyService.checkServing(base);
                if (bad != null) {
                    splash.showError("端口被别的实例占着", bad, this::restart);
                    return;
                }

                // 直接开首页，不带 #t=。
                // 服务端已关掉 AGY_REQUIRE_AUTHENTICATED_UI_BOOTSTRAP，
                // 首页 HTML 里 window.__APP_CONFIG__.csrfToken 就是真 token，
                // 首屏不需要握手，重载也不会因为一次性 token 用掉而白屏。
                String url = base + "/";
                Log.i(TAG, "loading " + url);
                runOnUiThread(() -> {
                    // splash 先留着：LS 首屏要 10 秒以上（13MB bundle + 一堆 RPC），
                    // 这期间直接露出 WebView 就是一片黑，用户会以为卡死了。
                    // 等到轮询确认 #root 有内容，再把 splash 淡出（见 onRendered）。
                    web.setAlpha(0f);
                    splash.setStatus("正在载入界面…");
                    web.loadUrl(url);
                });

                checkBlankLater();

                // 每次启动把会话镜像一份到 /sdcard/agy-backup。
                //
                // 为什么要自动做：Android 的签名规则是"证书不同只能卸载重装"，
                // 而卸载会清空 /data/data/com.ai.agy —— rootfs 里的会话一起没。
                // 用户不可能在卸载前刚好记得备份，所以在每次启动时顺手做掉：
                // 几十 MB 的增量拷贝，后台线程，失败不影响界面。
                // 装完新 APK 首次启动时 RuntimeInstaller.restoreFromSdcard 自动补回。
                new Thread(() -> {
                    try {
                        int n = RuntimeInstaller.backupToSdcard(
                                RuntimeInstaller.rootfsDir(MainActivity.this));
                        Log.i(TAG, "session mirrored to /sdcard/agy-backup (" + n + " entries)");
                    } catch (Exception ex) {
                        Log.w(TAG, "session mirror failed: " + ex.getMessage());
                    }
                }, "agy-backup").start();
            } catch (Exception e) {
                Log.e(TAG, "boot failed", e);
                String msg = e.getMessage();
                String t = AgyService.tail(6);
                if (!t.isEmpty()) msg = msg + "\n\n运行时输出：\n" + t;
                String hint = null;
                if (msg != null && msg.contains("assets 里没有")) {
                    hint = "这个 APK 打包时漏了运行环境，需要重新下载。";
                } else if (msg != null && (msg.contains("ENOSPC") || msg.contains("space"))) {
                    hint = "存储空间不足，清出约 1.5GB 后重试。";
                }
                final String fh = hint;
                splash.showError(msg == null ? e.toString() : msg, fh, this::restart);
            }
        }, "agy-boot").start();
    }

    /**
     * 轮询 #root 的渲染结果，直到有内容或超时。
     *
     * 为什么用 evaluateJavascript 而不是靠 onPageFinished：
     *   页面加载"成功"和"渲染出东西"是两件事。SPA 在 bundle 解析失败、
     *   首屏 API 401、WebView 太旧不认语法时，onPageFinished 照样回调，
     *   但 #root 是空的——用户看到的就是全黑。
     *
     * 为什么要轮询而不是探一次（踩过的坑）：
     *   LS 首屏要 10 秒以上（13MB bundle + 大量 RPC）。原来 8 秒探一次，
     *   探到的必然是空，于是把好页面盖成错误层——用户看到"界面出来 10 秒，
     *   然后报错"。实测探针返回 {"ok":true,"html":29328}，说明界面早就好了。
     *
     * 回调解码（第二个坑）：
     *   evaluateJavascript 给的是 JSON 编码后的字符串，形如
     *     "{\"ok\":true,\"html\":29328}"
     *   直接 contains("\"ok\":true") 永远匹配不上（前面有反斜杠）。
     *   这里先去掉反斜杠再判断，或者直接看 "ok":true / \"ok\":true 两种写法。
     */
    private void checkBlankLater() {
        final int intervalMs = 2000;
        final int maxRounds = 30;   // 60 秒
        pollRoot(0, intervalMs, maxRounds);
    }

    private void pollRoot(int round, int intervalMs, int maxRounds) {
        root.postDelayed(() -> {
            if (web == null) return;
            web.evaluateJavascript(
                    // 探针同时带上脚本标签状态：bundle 下载/解析失败的典型特征是
                    // <script> 还在而 #root 空；而首屏只是慢的时候 #root 会逐渐变长。
                    "(function(){var r=document.getElementById('root');"
                            + "var s=document.querySelectorAll('script').length;"
                            + "return JSON.stringify({ok:!!r&&r.childElementCount>0,"
                            + "html:r?r.innerHTML.length:0,scripts:s,"
                            + "rs:document.readyState,"
                            + "ua:navigator.userAgent,"
                            + "uad:navigator.userAgentData?1:0});})()",
                    value -> {
                        if (rootRendered(value)) {
                            onRendered();
                            return;
                        }
                        if (round + 1 >= maxRounds) {
                            showBlankDiagnostics(value);
                            return;
                        }
                        // 中途给一次进度反馈，避免 60 秒里看不出任何动静
                        if (round == 4) splash.setStatus("界面加载较慢，继续等待…");
                        pollRoot(round + 1, intervalMs, maxRounds);
                    });
        }, intervalMs);
    }

    /**
     * 判断探针回执是否表示"已经渲染"。
     *
     * evaluateJavascript 的返回值是 JSON 字符串字面量，
     * 里面的引号带反斜杠转义，所以两种写法都要认。
     */
    private static boolean rootRendered(String value) {
        if (value == null) return false;
        String flat = value.replace("\\\"", "\"");
        return flat.contains("\"ok\":true") || flat.contains("\"ok\": true");
    }

    /** 确认 #root 有内容：露出 WebView、收掉 splash。 */
    private void onRendered() {
        runOnUiThread(() -> {
            if (web != null) web.animate().alpha(1f).setDuration(180).start();
            if (splash.getVisibility() != View.VISIBLE) return;
            splash.animate().alpha(0f).setDuration(180)
                    .withEndAction(() -> splash.setVisibility(FrameLayout.GONE))
                    .start();
            // 渲染成功后旧的 JS 错误没意义了，清掉免得下次误报时混淆
            synchronized (jsErrors) {
                jsErrors.clear();
            }
        });
    }

    /**
     * 从 WebView 的默认 UA 里抠 Chrome 主版本号。
     * 抠不到返回 0（某些魔改内核不带 Chrome/ 段）。
     */
    private static int chromeMajor(String ua) {
        if (ua == null) return 0;
        Matcher m = Pattern.compile("Chrome/(\\d+)").matcher(ua);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /**
     * main.js 用到的语法/API 下限（实测逐项列举）：
     *   class static block      94
     *   Object.hasOwn           93
     *   Array.prototype.at      92
     *   structuredClone         98
     *   reportError             93
     * 取最大 → 98。低于这个数，bundle 在解析阶段就 SyntaxError，
     * #root 永远是空的，表现就是全黑，而且 console 里只有一行红字。
     */
    private static final int MIN_CHROME = 98;

    /** #root 空的时候，把能拿到的线索全摊在错误层上。 */
    private void showBlankDiagnostics(String probe) {
        StringBuilder b = new StringBuilder();
        b.append("等了 60 秒，#root 里始终没有内容。\n\n");
        b.append("探针：").append(probe).append("\n");
        String ua = android.webkit.WebSettings.getDefaultUserAgent(this);
        int major = chromeMajor(ua);
        b.append("内核主版本：").append(major == 0 ? "未知" : String.valueOf(major))
                .append("（main.js 需要 ≥ ").append(MIN_CHROME).append("）\n\n");
        if (major > 0 && major < MIN_CHROME) {
            b.append("根因基本确定：内核太旧，bundle 解析即失败。\n")
                    .append("修法：开发者选项 → WebView 实现 → 选 Chrome / Huawei WebView。\n\n");
        }

        // LS 是官方账号模式还是网管模式，决定了 RPC 失败是否正常
        String mode = "未知";
        try {
            String t = AgyService.fetchInlineToken(
                    "http://127.0.0.1:" + AgyService.LS_HTTP_PORT);
            mode = (t != null && !t.isEmpty()) ? "token 正常" : "token 为空（门禁实例？）";
        } catch (Exception ignored) {
        }
        b.append("端口 ").append(AgyService.LS_HTTP_PORT).append("：").append(mode).append("\n\n");

        synchronized (jsErrors) {
            if (!jsErrors.isEmpty()) {
                b.append("console.error：\n");
                int n = 0;
                for (String e : jsErrors) {
                    if (n++ >= 6) break;
                    b.append("  · ").append(e).append('\n');
                }
            } else {
                b.append("没有 console.error——bundle 可能根本没执行到。\n");
            }
        }
        runOnUiThread(() -> {
            if (web != null) web.setAlpha(0f);
            splash.setVisibility(FrameLayout.VISIBLE);
            splash.setAlpha(1f);
            splash.showError("Web UI 没有渲染", b.toString(), this::restart);
        });
    }

    /** 重试：清空 WebView、杀掉服务、重跑 boot。 */
    private void restart() {
        splash.setStatus("正在重试");
        // 不清 WebView 的话，重试会复用上一个页面的连接状态：
        // LS 被 stopService 杀掉后 socket 断掉，WebView 那边就报 ERR_CONNECTION_RESET，
        // 而不是老老实实重新 loadUrl 到新起的服务上。
        if (web != null) {
            web.stopLoading();
            web.loadUrl("about:blank");
        }
        synchronized (jsErrors) {
            jsErrors.clear();
        }
        try {
            stopService(new Intent(this, AgyService.class));
        } catch (Exception ignored) {
        }
        root.postDelayed(this::boot, 1200);
    }

    /** GET 一下看端口通没通。LS 对 / 返回 200 + HTML。 */
    private static boolean ping(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2500);
            c.setRequestMethod("GET");
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * POST /auth/mint 换一次性 bootstrapToken。
     * 注意必须带 Origin，否则 LS 回 403 Forbidden Origin。
     */
    private String mintBootstrapToken(String base) {
        String csrf = AgyService.readCsrfToken(this);
        if (csrf == null) {
            Log.w(TAG, "no csrf from discovery file");
            return null;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/auth/mint").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("x-codeium-csrf-token", csrf);
            c.setRequestProperty("Origin", base);
            try (OutputStream o = c.getOutputStream()) {
                o.write("{}".getBytes("UTF-8"));
            }
            if (c.getResponseCode() != 200) {
                Log.w(TAG, "mint HTTP " + c.getResponseCode());
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            Matcher m = Pattern.compile("\"bootstrapToken\"\\s*:\\s*\"([^\"]+)\"").matcher(sb);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            Log.w(TAG, "mint failed", e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
