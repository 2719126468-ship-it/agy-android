package com.ai.agy;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * 首次启动把 assets/rootfs.tar.xz 解到 files/rootfs/。
 *
 * 几个关键决定：
 *  1. 不整包读进内存。压缩包 ~180MB，解完 ~600MB，手机堆放不下。
 *     用 tar.xz 流式解压（xz 用 XZInputStream 需要额外依赖，
 *     所以构建期直接产出 .tar.gz 更省事 —— 见 workflow 里的 GZIP 分支）。
 *  2. 解压前先检查标记文件，已解过就跳过 —— 每次启动重解要 1-2 分钟。
 *  3. 解压走临时目录 + 原子重命名，中途被杀不会留下半残的 rootfs。
 */
public final class RuntimeInstaller {

    private static final String TAG = "agy";
    /**
     * 解包完成标记。
     *
     * 名字里带版本号：老版本解出来的 rootfs 是坏的（TarExtractor 不认
     * tar mode，所有文件落成 600，proot execve 直接 Permission denied，
     * 表现就是 "agy 已退出（1）"）。改标记名等于强制重解一次——
     * 否则手机上那份坏 rootfs 会一直留着，装新 APK 也没用。
     *
     * 动 TarExtractor / rootfs 内容时，把这个数字 +1。
     */
    private static final String MARKER = ".rootfs-ok-v3";

    /**
     * rootfs 在 assets 里的名字。
     *
     * 为什么不叫 rootfs.tar.gz：aapt2 会把 .gz 后缀的 asset 自动 gunzip，
     * 打包后变成 assets/rootfs.tar 且解压成 271MB，Java 侧 open 原名直接 FileNotFound。
     * 用 .img 后缀，内容和 gzip 流不变，名字不会被改写。
     */
    private static final String ASSET = "rootfs.img";

    public interface Progress {
        void on(String message);
    }

    private RuntimeInstaller() {}

    public static File rootfsDir(Context ctx) {
        return new File(ctx.getFilesDir(), "rootfs");
    }

    /** @return true 表示这次真的解了（首次或版本变化）。 */
    public static boolean ensureRootfs(Context ctx, Progress p) throws IOException {
        if (!hasAsset(ctx, ASSET)) {
            throw new IOException("安装包不完整：assets 里没有 " + ASSET
                    + "\n实际内容：" + listAssets(ctx)
                    + "\n请装带语言的版本（重新下载 APK 或重新构建）");
        }

        File dir = rootfsDir(ctx);
        File marker = new File(dir, MARKER);
        if (marker.exists()) {
            p.on("运行环境已就绪");
            return false;
        }

        File tmp = new File(ctx.getFilesDir(), "rootfs.tmp");
        deleteRecursive(tmp);
        if (!tmp.mkdirs() && !tmp.isDirectory()) {
            throw new IOException("无法创建临时目录 " + tmp);
        }

        p.on("首次启动：正在解压运行环境…");
        long total = assetSize(ctx, ASSET);
        long done = 0;

        try (InputStream raw = ctx.getAssets().open(ASSET);
             InputStream gz = new GZIPInputStream(raw, 1 << 16)) {
            TarExtractor ex = new TarExtractor(tmp);
            byte[] buf = new byte[1 << 16];
            int n;
            long lastReport = 0;
            while ((n = gz.read(buf)) > 0) {
                ex.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (now - lastReport > 800 && total > 0) {
                    int pct = (int) (done * 100 / total);
                    p.on("解压运行环境 " + pct + "%");
                    lastReport = now;
                }
            }
            ex.finish();
        }

        p.on("校验文件权限…");
        chmodTree(tmp);

        // 原子替换
        deleteRecursive(dir);
        if (!tmp.renameTo(dir)) {
            throw new IOException("无法重命名 rootfs");
        }
        try (OutputStream o = new FileOutputStream(marker)) {
            o.write("ok".getBytes());
        }
        p.on("运行环境准备完成");
        Log.i(TAG, "rootfs installed at " + dir);
        return true;
    }

    /**
     * assets 里这个文件有多大（用于算进度百分比）。
     *
     * 注意：AssetManager.open() 在没有这个文件时抛 FileNotFoundException，
     * 之前这里 catch 掉返回 0，结果打包装错名字时进度条永远是 0%，
     * 真正的错误被吞成一句 "启动失败：rootfs.tar.gz"。现在直接抛出去。
     */
    private static long assetSize(Context ctx, String name) throws IOException {
        try (InputStream in = ctx.getAssets().open(name)) {
            return Math.max(in.available(), 0);
        }
    }

    /** assets 里到底有没有这个文件。给启动失败时的诊断用。 */
    static boolean hasAsset(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 列出 assets 顶层名字，写进错误信息方便核对。 */
    static String listAssets(Context ctx) {
        try {
            String[] names = ctx.getAssets().list("");
            if (names == null || names.length == 0) return "(空)";
            StringBuilder b = new StringBuilder();
            for (String n : names) {
                if (b.length() > 0) b.append(", ");
                b.append(n);
            }
            return b.toString();
        } catch (IOException e) {
            return "(读取失败: " + e.getMessage() + ")";
        }
    }

    private static void chmodTree(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                f.setExecutable(true, false);
                chmodTree(f);
            } else {
                String n = f.getName();
                if (n.endsWith(".sh") || f.getParentFile().getName().equals("bin")
                        || f.getParentFile().getName().equals("sbin")) {
                    f.setExecutable(true, false);
                }
            }
        }
    }

    static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
