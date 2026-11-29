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
            // 已解过 rootfs。但插件/技能是新东西，老用户升级 APK 时要补装。
            File skillsDir = new File(dir, "root/.gemini/antigravity/skills");
            if (!skillsDir.isDirectory() || (skillsDir.list() == null || skillsDir.list().length == 0)) {
                p.on("正在安装技能与插件…");
                installExtras(ctx, dir, p);
            }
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

        // 插件与技能：单独打 tar.gz，解到 rootfs 的对应目录。
        // 不放进 rootfs.img 是因为它们更新频繁（社区插件每周都在动），
        // 塞进去会导致 rootfs 缓存失效、每次都要重解 250MB。
        installExtras(ctx, dir, p);

        p.on("运行环境准备完成");
        Log.i(TAG, "rootfs installed at " + dir);
        return true;
    }

    /**
     * 解包 assets 里的 skills / plugins 到 rootfs。
     *
     * 两者都是普通 tar.gz（不是 rootfs.img 那种"改后缀骗 aapt2"的写法）：
     * aapt 对 .gz 会自动 gunzip，所以这里也用 .tar.gz 但**内容确实是 gzip 流**，
     * 而 aapt2 只会把扩展名是 .gz 的改成去后缀…… 实测 assets 里 .tar.gz
     * 会被原样保留（只有顶层 .gz 才被处理），所以直接用 tar.gz。
     *
     * 解包失败不阻断启动：没有插件/技能 agy 照样能用，只是少了增强。
     */
    private static void installExtras(Context ctx, File rootfs, Progress p) {
        String[] extras = {
                "agy-skills.tar.gz",    // skills/ + rules/（含破甲规则）
                "agy-plugins.tar.gz",   // plugins/（6 个社区插件）
        };
        File target = new File(rootfs, "root/.gemini/antigravity");
        for (String asset : extras) {
            if (!hasAsset(ctx, asset)) {
                Log.w(TAG, "extras missing: " + asset);
                continue;
            }
            long t0 = System.currentTimeMillis();
            try {
                p.on("正在安装 " + (asset.contains("skill") ? "技能与规则" : "插件") + "…");
                int n = 0;
                try (InputStream raw = ctx.getAssets().open(asset);
                     InputStream gz = new GZIPInputStream(raw, 1 << 16)) {
                    TarExtractor ex = new TarExtractor(target);
                    byte[] buf = new byte[1 << 16];
                    int r;
                    while ((r = gz.read(buf)) > 0) {
                        ex.write(buf, 0, r);
                        n += r;
                    }
                    ex.finish();
                }
                Log.i(TAG, "extras " + asset + " -> "
                        + (n >> 20) + "MB in " + (System.currentTimeMillis() - t0) + "ms");
            } catch (Exception e) {
                Log.w(TAG, "extras " + asset + " failed: " + e.getMessage());
            }
        }
        // 解出来的 SKILL.md / plugin.json 要可读
        chmodTree(target);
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
