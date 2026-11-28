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
    private static final String MARKER = ".rootfs-ok";

    public interface Progress {
        void on(String message);
    }

    private RuntimeInstaller() {}

    public static File rootfsDir(Context ctx) {
        return new File(ctx.getFilesDir(), "rootfs");
    }

    /** @return true 表示这次真的解了（首次或版本变化）。 */
    public static boolean ensureRootfs(Context ctx, Progress p) throws IOException {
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
        long total = assetSize(ctx, "rootfs.tar.gz");
        long done = 0;

        try (InputStream raw = ctx.getAssets().open("rootfs.tar.gz");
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

    private static long assetSize(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            return in.available();
        } catch (Exception e) {
            return 0;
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
