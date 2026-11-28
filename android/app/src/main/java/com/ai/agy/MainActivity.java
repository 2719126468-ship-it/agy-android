package com.ai.agy;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * agy-android 主界面。
 *
 * 加载的是 agy 官方 language_server 自带的 Web UI —— 也就是桌面版 Electron
 * 窗口里那同一份前端（assets 内嵌在 222MB 二进制里，index.html 只有 3950 字节，
 * 真正的界面是 /main.js 13MB + /jetbox.css + /compiled_tailwind.css）。
 *
 * 为什么走 HTTP 而不是 HTTPS：
 *   language_server 同时开两个端口，HTTPS 用自签证书。WebView 对自签证书
 *   直接 onReceivedSslError 硬拦，没有可点的“继续前往”，表现就是“证书不安全”。
 *   而 HTTP 端口发的是同一份 UI，功能完全一致，所以直接用 HTTP。
 *
 * 鉴权：LS 要求 x-codeium-csrf-token。流程（从前端 main.js 逆出来的）：
 *   1. POST /auth/mint  header: x-codeium-csrf-token: <csrf>  body: {}
 *      -> {"bootstrapToken":"..."}
 *   2. 打开 http://127.0.0.1:<httpPort>/#t=<bootstrapToken>
 *      前端读 hash，POST /auth 换 sessionToken，写 localStorage，之后所有 RPC 带它
 */
public class MainActivity extends Activity {
    private static final String TAG = "agy";
    private static final int REQ_STORAGE = 1001;

    private WebView web;
    private FrameLayout root;
    private TextView status;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#121317"));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // 前端用 localStorage 存 sessionToken
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setTextZoom(100);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            s.setForceDark(WebSettings.FORCE_DARK_OFF);
        }
        web.setBackgroundColor(Color.parseColor("#121317"));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String host = u.getHost();
                // 本地服务（含 LS 自己的 /auth 回调）留在 WebView 里
                if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                    return false;
                }
                // Google 登录等外链交给系统浏览器，登录完手动回 App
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

        status = new TextView(this);
        status.setText("正在准备运行环境…");
        status.setTextColor(Color.parseColor("#9aa0ac"));
        status.setTextSize(13);
        status.setPadding(48, 48, 48, 48);

        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        root.addView(status, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        ensureStoragePermission();
        boot();
    }

    /** MANAGE_EXTERNAL_STORAGE 要用户手动在系统设置里给，走一次跳转。 */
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
                // 1) 首次启动解 rootfs
                RuntimeInstaller.ensureRootfs(this,
                        msg -> runOnUiThread(() -> status.setText(msg)));

                // 2) 起本地服务（PRoot + language_server）
                runOnUiThread(() -> status.setText("正在启动 agy 服务…"));
                Intent svc = new Intent(this, AgyService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }

                // 3) 等 LS 的 HTTP 端口（固定 18092）
                String base = "http://127.0.0.1:" + AgyService.LS_HTTP_PORT;
                boolean up = false;
                for (int i = 0; i < 180; i++) {
                    if (ping(base + "/")) { up = true; break; }
                    Thread.sleep(1000);
                    final int sec = i + 1;
                    runOnUiThread(() -> status.setText("等待 agy 启动… " + sec + "s"));
                }
                if (!up) {
                    runOnUiThread(() -> status.setText(
                            "agy 启动超时。查看日志：\n" + AgyService.LS_LOG));
                    return;
                }

                // 4) 用 CSRF 换 bootstrapToken，带 #t= 打开
                String token = mintBootstrapToken(base);
                String url = base + "/" + (token != null ? "#t=" + token : "");
                Log.i(TAG, "loading " + (token != null ? base + "/#t=***" : base + "/"));
                final String finalUrl = url;
                runOnUiThread(() -> {
                    status.setVisibility(TextView.GONE);
                    web.loadUrl(finalUrl);
                });
            } catch (Exception e) {
                Log.e(TAG, "boot failed", e);
                runOnUiThread(() -> status.setText("启动失败：" + e.getMessage()));
            }
        }, "agy-boot").start();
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
     * csrf 从 LS 写的发现文件里读（hub_&lt;httpPort&gt;.json）。
     */
    private String mintBootstrapToken(String base) {
        String csrf = AgyService.readCsrfToken(this);
        if (csrf == null) {
            Log.w(TAG, "no csrf from discovery file, UI will fall back to cookie auth");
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
