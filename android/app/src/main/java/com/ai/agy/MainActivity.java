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
        web.setWebViewClient(new WebViewClient() {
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
                    web.loadUrl(url);
                    // WebView 首帧出来再淡出 splash，避免白闪
                    web.setAlpha(0f);
                    web.animate().alpha(1f).setDuration(180).start();
                    splash.animate().alpha(0f).setDuration(180)
                            .withEndAction(() -> splash.setVisibility(FrameLayout.GONE))
                            .start();
                });

                // 空白兜底：8 秒后如果 #root 里还是空的，把 JS 错误摊出来。
                // 全黑不是"加载中"，是前端在 Fatal 之后什么都没渲染。
                checkBlankLater();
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
     * 探一次 #root 的渲染结果。
     *
     * 为什么用 evaluateJavascript 而不是靠 onPageFinished：
     *   页面加载"成功"和"渲染出东西"是两件事。SPA 在 bundle 解析失败、
     *   首屏 API 401、WebView 太旧不认语法时，onPageFinished 照样回调，
     *   但 #root 是空的——用户看到的就是全黑。
     */
    private void checkBlankLater() {
        root.postDelayed(() -> {
            if (web == null) return;
            web.evaluateJavascript(
                    "(function(){var r=document.getElementById('root');"
                            + "return JSON.stringify({ok:!!r&&r.childElementCount>0,"
                            + "html:r?r.innerHTML.length:0,"
                            + "ua:navigator.userAgent,"
                            + "uad:navigator.userAgentData?1:0});})()",
                    value -> {
                        if (value == null || !value.contains("\"ok\":true")) {
                            showBlankDiagnostics(value);
                        }
                    });
        }, 8000);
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
        b.append("页面加载了，但没有渲染出任何内容（#root 为空）。\n\n");
        b.append("探针：").append(probe).append("\n");
        String ua = android.webkit.WebSettings.getDefaultUserAgent(this);
        int major = chromeMajor(ua);
        b.append("WebView UA：").append(ua).append("\n");
        b.append("内核主版本：").append(major == 0 ? "未知" : String.valueOf(major))
                .append("（main.js 需要 ≥ ").append(MIN_CHROME).append("）\n\n");
        if (major > 0 && major < MIN_CHROME) {
            b.append("根因基本确定：内核太旧，bundle 解析即失败。\n")
                    .append("修法：开发者选项 → WebView 实现 → 选 Chrome / Huawei WebView")
                    .append("（本机已装 Chrome 138、Huawei WebView 114，系统自带那个是 83）。\n\n");
        }
        synchronized (jsErrors) {
            if (!jsErrors.isEmpty()) {
                b.append("console.error：\n");
                int n = 0;
                for (String e : jsErrors) {
                    if (n++ >= 5) break;
                    b.append("  · ").append(e).append('\n');
                }
            } else {
                b.append("没有 console.error——通常意味着 bundle 还没执行到，"
                        + "或 WebView 内核太旧直接语法失败。\n");
            }
        }
        splash.setVisibility(FrameLayout.VISIBLE);
        splash.setAlpha(1f);
        splash.showError("Web UI 没有渲染", b.toString(), this::restart);
    }

    /** 重试：杀掉服务、重跑 boot。 */
    private void restart() {
        splash.setStatus("正在重试");
        try {
            stopService(new Intent(this, AgyService.class));
        } catch (Exception ignored) {
        }
        root.postDelayed(this::boot, 600);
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
