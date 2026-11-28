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
                Log.d(TAG, "console: " + m.message() + " @" + m.lineNumber());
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
                    splash.showError(
                            "本地服务没有在 " + AgyService.LS_HTTP_PORT + " 端口起来。",
                            "常见原因：手机限制了后台子进程。\n"
                                    + "开发者选项里打开「停止限制子进程」后重试。",
                            this::restart);
                    return;
                }

                String token = mintBootstrapToken(base);
                String url = base + "/" + (token != null ? "#t=" + token : "");
                Log.i(TAG, "loading " + base + "/" + (token != null ? "#t=***" : ""));
                runOnUiThread(() -> {
                    web.loadUrl(url);
                    // WebView 首帧出来再淡出 splash，避免白闪
                    web.setAlpha(0f);
                    web.animate().alpha(1f).setDuration(180).start();
                    splash.animate().alpha(0f).setDuration(180)
                            .withEndAction(() -> splash.setVisibility(FrameLayout.GONE))
                            .start();
                });
            } catch (Exception e) {
                Log.e(TAG, "boot failed", e);
                String msg = e.getMessage();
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
