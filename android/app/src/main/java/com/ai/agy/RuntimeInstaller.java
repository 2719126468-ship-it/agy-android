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
    private static final String MARKER = ".rootfs-ok-v4";

    /**
     * rootfs 在 assets 里的名字。
     *
     * 为什么不叫 rootfs.tar.gz：aapt2 会把 .gz 后缀的 asset 自动 gunzip，
     * 打包后变成 assets/rootfs.tar 且解压成 271MB，Java 侧 open 原名直接 FileNotFound。
     * 用 .img 后缀，内容和 gzip 流不变，名字不会被改写。
     */
    private static final String ASSET = "rootfs.img";

    /**
     * 自定义项（skills / rules / plugins）的真正挂载点。
     *
     * LS 的 customization root 是 ~/.gemini/config/，插件放
     * plugins/&lt;name&gt;/plugin.json，skill 放 skills/&lt;name&gt;/SKILL.md，
     * always-on 规则放 rules/*.md。实测（GetAllPlugins / GetAllSkills /
     * GetAllRules 三个 RPC 都能立刻返回它们）：
     *
     *   ~/.gemini/config/plugins/x/plugin.json  -> 出现在 GetAllPlugins 里
     *   ~/.gemini/antigravity/plugins/x/...     -> 完全不出现
     *
     * 之前全装到了 ~/.gemini/antigravity/ 下——那是 app_data_dir（会话、
     * 缓存、conversations 的地盘），不是 customization root。所以磁盘上
     * 明明有 6 个插件、327 个 skill，UI 里却空空如也。
     */
    private static final String CUSTOM_ROOT = "root/.gemini/config";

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
            // 注意路径：必须在 customization root ~/.gemini/config/ 之下，
            // 见 installExtras 的说明。这里也顺手兼容旧路径（antigravity/skills）。
            File skillsDir = new File(dir, CUSTOM_ROOT + "/skills");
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

        // 升级时必须保住用户数据，否则每次换 APK 都等于清空重装：
        //   ~/.gemini/antigravity/   会话、brain、crashes、plugin_data、daemon 凭据
        //   ~/.gemini/config/        用户自己改过的 mcp_config.json / config.json
        //   ~/.gemini/oauth_creds.json  登录态
        //   /root/agy-ofm/key         上游网关 key
        // 之前直接 deleteRecursive(dir) 再 rename，这些全没了——用户看到的
        // 就是"装个新版本聊天记录全丢"。现在先搬到旧树旁边，解完再合回去。
        if (dir.isDirectory()) {
            p.on("正在备份旧数据…");
            try {
                backupToSdcard(dir);   // 换签名要卸载重装时，这份是唯一保命的东西
            } catch (Exception e) {
                Log.w(TAG, "backup failed: " + e.getMessage());
            }
            p.on("正在迁移旧数据…");
            try {
                migrateUserData(dir, tmp);
            } catch (Exception e) {
                Log.w(TAG, "migrate failed: " + e.getMessage());
            }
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

        // 从 /sdcard/agy-backup 恢复会话（换签名必须卸载重装时用得上，见 restoreFromSdcard）
        try {
            int n = restoreFromSdcard(dir);
            if (n > 0) {
                p.on("已从 SD 卡恢复 " + n + " 项历史数据");
                Log.i(TAG, "restored " + n + " entries from /sdcard/agy-backup");
            }
        } catch (Exception e) {
            Log.w(TAG, "restore failed: " + e.getMessage());
        }

        p.on("运行环境准备完成");
        Log.i(TAG, "rootfs installed at " + dir);
        return true;
    }

    /** 换签名必须卸载时用的外部备份目录（App 私有目录会被一起删）。 */
    public static File backupDir() {
        return new File("/sdcard/agy-backup");
    }

    /**
     * 把会话/登录态/插件配置导出到 /sdcard/agy-backup。
     *
     * 为什么需要：Android 不允许"换签名覆盖安装"——证书不同时只能先卸载。
     * 卸载会清掉 /data/data/com.ai.agy 整个目录，rootfs 里的会话就没了。
     * /sdcard 不会被清，所以换签名前先把这几样拷出来，装完再 restore。
     *
     * 导出内容（都是用户产生的，镜像自带的不要）：
     *   antigravity/{conversations,brain,plugin_data,conversation_summaries.db,antigravity_state.pbtxt}
     *   config/config.json, config/mcp_config.json
     *   oauth_creds.json
     *   agy-ofm/key, agy-ofm/env
     *
     * @return 导出的条目数
     */
    public static int backupToSdcard(File rootfs) throws IOException {
        File dst = backupDir();
        //noinspection ResultOfMethodCallIgnored
        dst.mkdirs();
        int n = 0;
        String[] rels = {
                "root/.gemini/antigravity/conversations",
                "root/.gemini/antigravity/brain",
                "root/.gemini/antigravity/plugin_data",
                "root/.gemini/antigravity/conversation_summaries.db",
                "root/.gemini/antigravity/antigravity_state.pbtxt",
                "root/.gemini/config/config.json",
                "root/.gemini/config/mcp_config.json",
                "root/.gemini/oauth_creds.json",
                "root/.gemini/antigravity-cli/oauth_creds.json",
                "root/.gemini/antigravity-cli/installation_id",
                "root/agy-ofm/key",
                "root/agy-ofm/env",
        };
        for (String rel : rels) {
            File src = new File(rootfs, rel);
            if (!src.exists()) continue;
            copyInto(src, new File(dst, rel.replace('/', '_')));
            n++;
        }
        try (FileOutputStream o = new FileOutputStream(new File(dst, "MANIFEST.txt"))) {
            o.write(("agy backup " + new java.util.Date() + "\nrootfs=" + rootfs + "\n"
                    + "restore: 装完新 APK 启动一次即可，RuntimeInstaller 会自动合并回去。\n")
                    .getBytes("UTF-8"));
        }
        Log.i(TAG, "backup " + n + " entries -> " + dst);
        return n;
    }

    /**
     * 启动时把 /sdcard/agy-backup 合回 rootfs（不覆盖新装内容，只补缺的）。
     *
     * 只在目标不存在时才拷，避免旧会话盖掉新版镜像里的东西。
     */
    private static int restoreFromSdcard(File rootfs) throws IOException {
        File src = backupDir();
        if (!src.isDirectory()) return 0;
        String[] rels = {
                "root/.gemini/antigravity/conversations",
                "root/.gemini/antigravity/brain",
                "root/.gemini/antigravity/plugin_data",
                "root/.gemini/antigravity/conversation_summaries.db",
                "root/.gemini/antigravity/antigravity_state.pbtxt",
                "root/.gemini/config/config.json",
                "root/.gemini/config/mcp_config.json",
                "root/.gemini/oauth_creds.json",
                "root/.gemini/antigravity-cli/oauth_creds.json",
                "root/.gemini/antigravity-cli/installation_id",
                "root/agy-ofm/key",
                "root/agy-ofm/env",
        };
        int n = 0;
        for (String rel : rels) {
            File from = new File(src, rel.replace('/', '_'));
            if (!from.exists()) continue;
            File to = new File(rootfs, rel);
            if (to.exists()) continue;     // 新树已有，不覆盖
            File parent = to.getParentFile();
            if (parent != null) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            copyInto(from, to);
            n++;
        }
        return n;
    }

    /**
     * 把一个目录整棵拷进目标（目标已存在则合并，同名以 src 为准）。
     * 用流式拷贝，不整包读内存：conversations 可能有几百 MB。
     */
    private static void copyInto(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dst.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) {
                for (File k : kids) copyInto(k, new File(dst, k.getName()));
            }
        } else if (src.isFile()) {
            File parent = dst.getParentFile();
            if (parent != null) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (InputStream in = new java.io.FileInputStream(src);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }

    /**
     * 把旧 rootfs 里的用户数据搬进刚解出来的新树。
     *
     * 原则：只搬"用户产生的"，不搬"镜像提供的"。
     *   antigravity/   整棵搬（会话、brain、crashes、plugin_data、daemon/凭据）
     *   config/        只搬 json 配置，不搬 plugins/skills/rules（那些由 assets 提供，
     *                  否则旧版插件会盖掉新版）
     *   oauth_creds.json、agy-ofm/key、agy-ofm/env  单独搬
     *
     * 注意 rootfs 里的路径是 Debian 侧绝对路径（/root/...），
     * 在 Java 侧就是 <rootfs>/root/...。
     */
    private static void migrateUserData(File oldRoot, File newRoot) throws IOException {
        int moved = 0;

        // 1. ~/.gemini/antigravity 整棵
        File oldAg = new File(oldRoot, "root/.gemini/antigravity");
        File newAg = new File(newRoot, "root/.gemini/antigravity");
        if (oldAg.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            newAg.mkdirs();
            File[] kids = oldAg.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    // builtin/ 和 lib/ 是镜像自带的，跟着新 rootfs 走
                    String n = k.getName();
                    if ("builtin".equals(n) || "lib".equals(n)) continue;
                    copyInto(k, new File(newAg, n));
                    moved++;
                }
            }
        }

        // 2. ~/.gemini/config 里的 json（不含 plugins/skills/rules）
        File oldCfg = new File(oldRoot, "root/.gemini/config");
        File newCfg = new File(newRoot, "root/.gemini/config");
        if (oldCfg.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            newCfg.mkdirs();
            File[] kids = oldCfg.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    String n = k.getName();
                    if ("plugins".equals(n) || "skills".equals(n) || "rules".equals(n)) continue;
                    if (k.isDirectory() && !"projects".equals(n)) continue;
                    copyInto(k, new File(newCfg, n));
                    moved++;
                }
            }
        }

        // 3. 登录态与网关 key
        for (String rel : new String[]{
                "root/.gemini/oauth_creds.json",
                "root/.gemini/antigravity-cli/oauth_creds.json",
                "root/.gemini/antigravity-cli/installation_id",
                "root/agy-ofm/key",
                "root/agy-ofm/env",
        }) {
            File a = new File(oldRoot, rel);
            if (a.isFile()) {
                File b = new File(newRoot, rel);
                File parent = b.getParentFile();
                if (parent != null) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                copyInto(a, b);
                moved++;
            }
        }
        Log.i(TAG, "migrated " + moved + " user entries from old rootfs");
    }

    /**
     * 解包 assets 里的 skills / rules / plugins 到 customization root。
     *
     * 两者都是普通 tar.gz（不是 rootfs.img 那种"改后缀骗 aapt2"的写法）：
     * aapt 对 .gz 会自动 gunzip，所以这里也用 .tar.gz 但**内容确实是 gzip 流**，
     * 而 aapt2 只会把扩展名是 .gz 的改成去后缀…… 实测 assets 里 .tar.gz
     * 会被原样保留（只有顶层 .gz 才被处理），所以直接用 tar.gz。
     *
     * 目标目录是 ~/.gemini/config/（CUSTOM_ROOT），不是 antigravity/。
     * 目录结构在 tar 里已经带好了：skills/、rules/、plugins/。
     *
     * 解包失败不阻断启动：没有插件/技能 agy 照样能用，只是少了增强。
     */
    private static void installExtras(Context ctx, File rootfs, Progress p) {
        String[] extras = {
                "agy-skills.tar.gz",    // skills/ + rules/（含 always-on 规则）
                "agy-plugins.tar.gz",   // plugins/（6 个社区插件）
        };
        File target = new File(rootfs, CUSTOM_ROOT);
        //noinspection ResultOfMethodCallIgnored
        target.mkdirs();
        // 老版本装错位置（antigravity/ 下）。留着会让 GetAllSkills 出现
        // 重复条目，且 UI 的 customizations 页会把它们当成散装自定义项。
        for (String stale : new String[]{"skills", "rules"}) {
            File old = new File(rootfs, "root/.gemini/antigravity/" + stale);
            if (old.isDirectory()) {
                deleteRecursive(old);
                Log.i(TAG, "removed stale " + old);
            }
        }
        File oldPlugins = new File(rootfs, "root/.gemini/antigravity/plugins");
        if (oldPlugins.isDirectory()) {
            deleteRecursive(oldPlugins);
            Log.i(TAG, "removed stale " + oldPlugins);
        }
        for (String asset : extras) {
            // aapt2 会把 assets 里以 .gz 结尾的名字改写成去掉 .gz 的名字，
            // 并且**顺手把内容 gunzip 掉**。实测 r36：
            //   assets/agy-plugins.tar.gz -> assets/agy-plugins.tar（54MB，stored）
            //   assets/agy-skills.tar.gz  -> assets/agy-skills.tar（5.3MB）
            // 所以按原名 open 必然 FileNotFound，插件和技能一个都装不上。
            // rootfs.img 用的是"改后缀骗 aapt2"的老办法（内容仍是 gzip），
            // 这里没法照抄：aapt 只对 .gz 结尾做这件事，叫 .img 也一样会解压？
            // —— 不会，aapt2 只处理 .gz，所以 rootfs.img 保持 gzip 流。
            // 对这两个包的处理：先探原名，再探去后缀名，并且按魔数判断是否还是 gzip。
            String actual = null;
            for (String cand : new String[]{asset, asset.substring(0, asset.length() - 3)}) {
                if (hasAsset(ctx, cand)) { actual = cand; break; }
            }
            if (actual == null) {
                Log.w(TAG, "extras missing: " + asset);
                continue;
            }
            long t0 = System.currentTimeMillis();
            try {
                p.on("正在安装 " + (asset.contains("skill") ? "技能与规则" : "插件") + "…");
                int n = 0;
                InputStream raw = ctx.getAssets().open(actual);
                InputStream body;
                // 魔数 1f 8b = 还是 gzip；否则 aapt2 已经帮我们解过了，直接当 tar 读
                java.io.PushbackInputStream pb = new java.io.PushbackInputStream(raw, 2);
                int b0 = pb.read(), b1 = pb.read();
                if (b1 >= 0) pb.unread(b1);
                if (b0 >= 0) pb.unread(b0);
                if (b0 == 0x1f && b1 == 0x8b) {
                    body = new GZIPInputStream(pb, 1 << 16);
                    Log.i(TAG, "extras " + actual + " is gzip");
                } else {
                    body = pb;
                    Log.i(TAG, "extras " + actual + " is raw tar (aapt2 gunzipped it)");
                }
                try {
                    TarExtractor ex = new TarExtractor(target);
                    byte[] buf = new byte[1 << 16];
                    int r;
                    while ((r = body.read(buf)) > 0) {
                        ex.write(buf, 0, r);
                        n += r;
                    }
                    ex.finish();
                } finally {
                    body.close();
                }
                Log.i(TAG, "extras " + asset + " -> "
                        + (n >> 20) + "MB in " + (System.currentTimeMillis() - t0) + "ms");
            } catch (Exception e) {
                Log.w(TAG, "extras " + asset + " failed: " + e.getMessage());
            }
        }
        // always-on 规则：以 assets/agy-rules.md 为准，覆盖 tar 里那份。
        // 单独留一个 asset 是为了能只改规则、不重打 1.4MB 的 skills 包。
        if (hasAsset(ctx, "agy-rules.md")) {
            File rules = new File(target, "rules");
            //noinspection ResultOfMethodCallIgnored
            rules.mkdirs();
            try (InputStream in = ctx.getAssets().open("agy-rules.md");
                 FileOutputStream out = new FileOutputStream(new File(rules, "AGENTS.md"))) {
                byte[] buf = new byte[1 << 13];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            } catch (Exception e) {
                Log.w(TAG, "rules asset failed: " + e.getMessage());
            }
            Log.i(TAG, "rules -> " + rules + "/AGENTS.md");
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
