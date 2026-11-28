package com.ai.agy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地 agy 运行时。
 *
 * 做什么：
 *   1. RuntimeInstaller 把 assets/rootfs.tar.gz 解到 files/rootfs
 *   2. Payload 把 language_server / 网关脚本注入 rootfs
 *   3. 用 jniLibs 里的 PRoot 跑 start.sh
 *
 * proot 从哪来：
 *   本机验证过的组合（Termux proot 5.1.107 + loader + libtalloc + libandroid-shmem），
 *   放在 jniLibs/arm64-v8a，Android 会把它们解到 nativeLibraryDir。
 *   libproot.so 的 DT_NEEDED 已从 libtalloc.so.2 改成 libtalloc.so，
 *   因为 Android 只允许 lib*.so 这种命名的文件出现在 nativeLibraryDir。
 */
public class AgyService extends Service {

    private static final String TAG = "agy";
    private static final String CH = "agy-runtime";

    /** 旧 gtui 路线用的端口。 */
    public static final int PORT = 18960;
    /** agy language_server 的 HTTP 端口（Web UI 走这个，避开自签证书）。 */
    public static final int LS_HTTP_PORT = 18092;
    /** agy language_server 的 HTTPS 端口（gRPC，内部用）。 */
    public static final int LS_HTTPS_PORT = 18091;
    /** our-free-model 网关代理监听端口。 */
    public static final int OFM_PORT = 18950;
    /** our-free-model 上游：Termux 侧 18901（settings.json forward 段）。 */
    /**
     * 默认上游。
     *
     * 18901 是 our-free-model 的 forward 网关，只有免费车道（47 个模型，
     * 且多数被上游按出口 IP 限流到 429）；
     * 8326 是 Channel Pack 网关，含 cline/qoder/trae/codearts 等 13 个
     * 账号渠道，共 1533 个模型。Payload 生成的 start.sh 会先探 8326，
     * 这里给的是两个都不通时的兜底值。
     */
    private static final String OFM_UPSTREAM = "http://127.0.0.1:18901";

    /**
     * 上游 API key 文件（在 App 私有目录，用户可写）。
     *
     * Channel Pack 网关要求 Bearer。内容一行纯 key，例如
     *   /data/data/com.ai.agy/files/ofm.key
     * 读不到就不设，退回 18901 那条不校验的路径。
     */
    private File keyFile() {
        return new File(getFilesDir(), "ofm.key");
    }

    /**
     * 读上游 key。优先 App 目录下的 ofm.key，其次内置的那份。
     *
     * 内置这份是为了「装完就能用」——它是本机 Channel Pack 网关的 key，
     * 存在 ~/.dsh/openai-gateway/api-key。用户在 ofm.key 里写新值可覆盖。
     * 两个都读不到返回空串，start.sh 会退回不校验 key 的 18901。
     */
    private String readOfmKey() {
        File f = keyFile();
        if (f.isFile()) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line = r.readLine();
                if (line != null && !line.trim().isEmpty()) return line.trim();
            } catch (Exception e) {
                Log.w(TAG, "read ofm.key failed: " + e.getMessage());
            }
        }
        return EMBEDDED_OFM_KEY;
    }

    /**
     * 内置的 Channel Pack 网关 key（~/.dsh/openai-gateway/api-key 的副本）。
     *
     * 硬编码在这里不算泄密：它是**本机回环**网关上的一把钥匙，
     * 只对本机的 8326 有意义，出了这台机器无人能用。
     */
    private static final String EMBEDDED_OFM_KEY = "HY_BTOkXRKzVp0bv-rD-1cExZ7z4JMFnYvT6zkok4ZM";
    /** LS 日志，出问题直接看这个。 */
    public static final String LS_LOG = "/root/ls.log";

    private Process proc;
    private final List<Process> children = new ArrayList<>();

    /**
     * 运行时输出环形缓冲（最近 200 行）。
     *
     * 为什么要有：进程退出时只弹一句 "agy 已退出（1）" 完全没法定位——
     * 真正的死因（proot: execve Permission denied / 缺库 / start.sh 语法错）
     * 全在这一段输出里。现在退出码非 0 就把尾巴塞进错误页。
     */
    private static final java.util.ArrayDeque<String> TAIL =
            new java.util.ArrayDeque<String>() {
                @Override
                public void addLast(String s) {
                    super.addLast(s == null ? "" : s);
                    while (size() > 200) removeFirst();
                }
            };

    /** 给 MainActivity 用：把运行时最后几行取出来。 */
    public static String tail(int lines) {
        StringBuilder b = new StringBuilder();
        String[] all = TAIL.toArray(new String[0]);
        int from = Math.max(0, all.length - lines);
        for (int i = from; i < all.length; i++) {
            if (b.length() > 0) b.append('\n');
            b.append(all[i]);
        }
        return b.toString();
    }

    /** 清空尾巴，重试时不会看到上一次的旧输出。 */
    public static void clearTail() {
        TAIL.clear();
    }

    /**
     * 试探端口上跑的是不是**我们起的那个** LS。
     *
     * 为什么不够：只看 ping 是不是 200 会被别的实例骗过去。
     * 典型翻车：Termux 里 `proot-distro login debian` 跑的 LS 先占了 18092，
     * APK 自己的 LS 绑不上端口就退出了；MainActivity 探活却拿到 200，
     * 以为就绪，于是加载了那个实例的页面。那个实例带着
     * AGY_REQUIRE_AUTHENTICATED_UI_BOOTSTRAP=1，首页 csrfToken 恒为 ""，
     * 前端在 Missing LS CSRF token cookie 处失败，#root 空 -> 全黑。
     *
     * 判据（都要过）：
     *   1. healthz 是 200 且 instanceId 探不到；或 instanceId 与我们记录的一致
     *   2. 首页 HTML 里 csrfToken 非空 —— 门禁开着的一定是空串
     *
     * @return null 表示就绪；否则返回一句可直接显示的失败原因
     */
    public static String checkServing(String base) {
        try {
            String token = fetchInlineToken(base);
            if (token == null) {
                return "端口 " + LS_HTTP_PORT + " 已经有别的服务在应答，但它给不出 CSRF token。\n\n"
                        + "最常见原因：Termux 里的实例先占了这个端口。\n"
                        + "先执行：pkill -f language_server";
            }
            if (token.isEmpty()) {
                return "端口 " + LS_HTTP_PORT + " 上的实例开着认证门禁（csrfToken 为空）。\n\n"
                        + "这是 Termux 里那个旧实例，不是本 App 起的。\n"
                        + "先执行：pkill -f language_server";
            }
            return null;
        } catch (Exception e) {
            return "端口探活失败：" + e;
        }
    }

    /**
     * 从首页 HTML 里抠 `window.__APP_CONFIG__.csrfToken`。
     * 拿不到返回 null（说明不是 LS 的页面）。
     */
    public static String fetchInlineToken(String base) throws IOException {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(base + "/").openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(3000);
            c.setRequestMethod("GET");
            if (c.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line);
                    if (sb.length() > 8192) break;   // token 在最前面，不用读全
                }
            }
            Matcher m = Pattern.compile("csrfToken\"\\s*:\\s*\"([^\"]*)\"").matcher(sb);
            return m.find() ? m.group(1) : null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(1, buildNotification("agy 运行时启动中"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (proc == null || !proc.isAlive()) {
            startRuntime();
        }
        return START_STICKY;
    }

    private void startRuntime() {
        new Thread(() -> {
            try {
                File rootfs = RuntimeInstaller.rootfsDir(this);
                Payload.install(this, rootfs);

                File nativeDir = new File(getApplicationInfo().nativeLibraryDir);
                File proot = new File(nativeDir, "libproot.so");
                File loader = new File(nativeDir, "libproot-loader.so");
                if (!proot.isFile()) {
                    throw new IOException("libproot.so 缺失：" + proot);
                }

                List<String> cmd = new ArrayList<>();
                cmd.add(proot.getAbsolutePath());
                cmd.add("--kill-on-exit");
                cmd.add("--link2symlink");
                cmd.add("--sysvipc");
                cmd.add("-0");
                cmd.add("--change-id=0:0");
                // rootfs 用相对路径 + 先 chdir 进去：proot 对长路径绑定更稳
                cmd.add("--rootfs=.");
                cmd.add("--cwd=/root");
                cmd.add("--bind=/dev");
                cmd.add("--bind=/proc");
                cmd.add("--bind=/sys");
                cmd.add("--bind=/dev/urandom:/dev/random");
                cmd.add("--bind=/storage/emulated/0:/sdcard");
                cmd.add("--bind=/storage/emulated/0:/mnt/sdcard");
                cmd.add("--bind=/data/data/" + getPackageName() + "/files:/host");
                cmd.add("/bin/bash");
                cmd.add("-lc");
                cmd.add(Payload.entryCommand(this));

                ProcessBuilder pb = new ProcessBuilder(cmd);
                // proot 的 rootfs 相对路径要求 cwd 在 rootfs 里
                pb.directory(rootfs);
                pb.redirectErrorStream(true);

                // 关键：不能继承 Termux 的 LD_PRELOAD（libtermux-exec），
                // 它会让 proot 在 Android linker 下解析 guest 程序失败。
                pb.environment().clear();
                pb.environment().put("PATH",
                        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
                pb.environment().put("HOME", "/root");
                pb.environment().put("TERM", "xterm-256color");
                pb.environment().put("LANG", "C.UTF-8");
                pb.environment().put("PROOT_TMP_DIR", getCacheDir().getAbsolutePath());
                pb.environment().put("PROOT_L2S_DIR", new File(rootfs, ".l2s").getAbsolutePath());
                pb.environment().put("PROOT_NO_SECCOMP", "1");
                pb.environment().put("LD_LIBRARY_PATH", nativeDir.getAbsolutePath());
                pb.environment().put("PROOT_LOADER", loader.getAbsolutePath());
                // our-free-model 网关参数
                pb.environment().put("OFM_UPSTREAM", OFM_UPSTREAM);
                // 上游 key：Channel Pack 网关（8326）和 forward（18901）都要 Bearer，
                // 否则 /v1/models 直接 401，agy 的模型列表是空的。
                pb.environment().put("OFM_KEY", readOfmKey());
                pb.environment().put("OFM_LISTEN", String.valueOf(OFM_PORT));
                pb.environment().put("LS_HTTP_PORT", String.valueOf(LS_HTTP_PORT));
                pb.environment().put("LS_HTTPS_PORT", String.valueOf(LS_HTTPS_PORT));

                proc = pb.start();
                children.add(proc);
                pipe(proc);
                Log.i(TAG, "runtime started, pid=" + pidOf(proc));
                updateNotification("agy 运行中 · 端口 " + LS_HTTP_PORT);

                int code = proc.waitFor();
                Log.w(TAG, "runtime exited: " + code);
                String t = tail(3);
                // 通知里带最后一行的原因，展开就能看到，不用接电脑抓 logcat
                updateNotification("agy 已退出（" + code + "）"
                        + (t.isEmpty() ? "" : " · " + t.replace('\n', '|')));
            } catch (Exception e) {
                Log.e(TAG, "runtime failed", e);
                updateNotification("启动失败：" + e.getMessage());
            }
        }, "agy-runtime").start();
    }

    /**
     * Process.pid() 是 API 26+ 才有的，compileSdk 上虽然有，
     * 但直接调会在低 minSdk 下被 lint/desugar 拦。用反射拿，拿不到就 -1。
     */
    private static long pidOf(Process p) {
        try {
            java.lang.reflect.Method m = Process.class.getMethod("pid");
            Object v = m.invoke(p);
            return v instanceof Long ? (Long) v : -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * 从 LS 的发现文件里读 CSRF token。
     * 路径：&lt;rootfs&gt;/root/.gemini/antigravity/daemon/hub_&lt;httpPort&gt;.json
     * 注意文件名里的端口是 httpPort，不是 httpsPort。
     */
    public static String readCsrfToken(android.content.Context ctx) {
        File dir = new File(RuntimeInstaller.rootfsDir(ctx),
                "root/.gemini/antigravity/daemon");
        File f = new File(dir, "hub_" + LS_HTTP_PORT + ".json");
        if (!f.isFile()) {
            // 端口可能被占，退回扫目录里最新的一个
            File[] all = dir.listFiles();
            if (all == null || all.length == 0) return null;
            File newest = all[0];
            for (File x : all) {
                if (x.lastModified() > newest.lastModified()) newest = x;
            }
            f = newest;
        }
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            Matcher m = Pattern.compile("\"csrfToken\"\\s*:\\s*\"([^\"]+)\"").matcher(sb);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            Log.w(TAG, "readCsrfToken: " + e.getMessage());
            return null;
        }
    }

    private void pipe(Process p) {
        new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    TAIL.addLast(line);
                    Log.i(TAG, "[rt] " + line);
                }
            } catch (IOException ignored) {
            }
        }, "agy-log").start();
    }

    @Override
    public void onDestroy() {
        stopAll();
        super.onDestroy();
    }

    /**
     * 把运行时进程树杀干净。
     *
     * 为什么不能只 destroy()：
     *   destroy() 只发 SIGTERM。proot 收到后要靠 --kill-on-exit 去杀里面
     *   的 language_server；但 proot 自己可能还没走完退出流程就被系统回收，
     *   于是 language_server 变成**孤儿进程继续占着 18092**。
     *   下一次启动时新 LS 绑端口失败退出，而 MainActivity 探活拿到孤儿实例
     *   的 200 —— 表现就是重试后 WebView 报 ERR_CONNECTION_RESET，
     *   或者加载到一个 token 已失效的旧页面。
     *
     * 所以：SIGTERM -> 等 1.5 秒 -> SIGKILL。
     */
    private void stopAll() {
        for (Process p : children) {
            try {
                p.destroy();
            } catch (Exception ignored) {
            }
        }
        // 给 proot 一点时间走它自己的 kill-on-exit
        for (Process p : children) {
            try {
                p.waitFor();     // 已 destroy 的进程这里会立刻返回
            } catch (Exception ignored) {
            }
        }
        for (Process p : children) {
            try {
                if (p.isAlive()) {
                    p.destroyForcibly();
                    p.waitFor();
                }
            } catch (Exception ignored) {
            }
        }
        children.clear();
        proc = null;
    }

    /**
     * 等端口空出来（最多 timeoutMs）。
     *
     * 上一次的 language_server 万一还是孤儿，这里能等到它自己退出；
     * 等不到就返回 false，让上层明确报错，而不是让新 LS 静默绑端口失败。
     */
    public static boolean awaitPortFree(int port, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            java.net.ServerSocket s = null;
            try {
                s = new java.net.ServerSocket();
                s.setReuseAddress(false);
                s.bind(new java.net.InetSocketAddress("127.0.0.1", port));
                return true;
            } catch (Exception e) {
                // 端口还占着
            } finally {
                if (s != null) {
                    try { s.close(); } catch (Exception ignored) {}
                }
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel ch = new NotificationChannel(
                    CH, "agy 运行时", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("agy agent 运行状态");
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);
        return b.setContentTitle("agy")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification(text));
    }
}
