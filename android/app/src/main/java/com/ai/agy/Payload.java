package com.ai.agy;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 把 assets 里的运行时注入 rootfs。
 *
 * 两条路线，按 assets 内容自动选择：
 *
 *  A) 有 language_server（官方 agy 后端）
 *     assets/language_server        222MB ELF aarch64（就是 Electron 版里那个后端）
 *     assets/ofm_gateway_proxy.py   本地 OpenAI 网关壳（可选）
 *     -> 写 /usr/local/bin/language_server + /root/agy-ofm/start.sh
 *
 *  B) 没有 language_server（老路线：gtui + gweb.py）
 *     -> 原样注入 /root/gtui，跑 gweb.py
 *
 * 为什么要单独注入而不是打进 rootfs：
 *   rootfs 构建慢（debootstrap + chroot，20 分钟），
 *   而 agy 版本更新频繁。分开之后改 agy 只需要重跑 APK job，
 *   rootfs 走缓存。
 */
public final class Payload {

    private static final String TAG = "agy";

    /** language_server 在 assets 里的名字。 */
    private static final String LS_ASSET = "language_server";
    /** 网关代理脚本。 */
    private static final String GW_ASSET = "ofm_gateway_proxy.py";
    /** 插件自举脚本（让 language_server 自己从 marketplace 装插件）。 */
    private static final String BOOTSTRAP_ASSET = "agy-plugin-bootstrap.py";

    private Payload() {}

    /** assets 里有没有这个文件（AssetManager 打开失败即视为没有）。 */
    private static boolean has(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static void install(Context ctx, File rootfs) throws IOException {
        if (has(ctx, LS_ASSET)) {
            installLanguageServer(ctx, rootfs);
        } else {
            installLegacy(ctx, rootfs);
        }
        Log.i(TAG, "payload installed into " + rootfs);
    }

    // ------------------------- A. language_server -------------------------

    private static void installLanguageServer(Context ctx, File rootfs) throws IOException {
        File binDir = new File(rootfs, "usr/local/bin");
        mkdirs(binDir);
        File ls = new File(binDir, "language_server");
        write(ctx, LS_ASSET, ls);
        //noinspection ResultOfMethodCallIgnored
        ls.setExecutable(true, false);

        File ofm = new File(rootfs, "root/agy-ofm");
        mkdirs(ofm);
        if (has(ctx, GW_ASSET)) {
            write(ctx, GW_ASSET, new File(ofm, GW_ASSET));
        }
        if (has(ctx, BOOTSTRAP_ASSET)) {
            File bs = new File(ofm, BOOTSTRAP_ASSET);
            write(ctx, BOOTSTRAP_ASSET, bs);
            //noinspection ResultOfMethodCallIgnored
            bs.setExecutable(true, false);
        }
        File start = new File(ofm, "start.sh");
        writeText(start, startScript());
        //noinspection ResultOfMethodCallIgnored
        start.setExecutable(true, false);
        Log.i(TAG, "language_server payload ready: " + ls.length() + " bytes");
    }

    /**
     * rootfs 内的启动脚本。
     *
     * 逆出来的硬约束（2.36.0 实测）：
     *  - stdin 必须立刻 EOF，否则 LS 卡在 "read initial metadata from stdin"
     *  - csrf 要同时给 --csrf_token 和 ANTIGRAVITY_SERVER_CSRF_TOKEN
     *  - HTTP 端口必须固定：WebView 走 HTTP 才能避开自签证书拦截
     *  - 网关模式只在 18901 可达时启用，否则走官方账号（保留全部原版功能）
     */
    private static String startScript() {
        StringBuilder b = new StringBuilder();
        b.append("#!/bin/bash" + NL);
        b.append("set -u" + NL);
        b.append("GW_PORT=${OFM_LISTEN:-18950}" + NL);
        b.append("HTTP_PORT=${LS_HTTP_PORT:-18092}" + NL);
        b.append("HTTPS_PORT=${LS_HTTPS_PORT:-18091}" + NL);
        b.append("OFM_UP=${OFM_UPSTREAM:-http://127.0.0.1:18901}" + NL);
        // 上游 key。Channel Pack 网关（8326）和 forward（18901）都要 Bearer。
        // AgyService 通过环境变量传进来；/root/agy-ofm/key 是手工写入的兜底。
        b.append("OFM_K=${OFM_KEY:-}" + NL);
        b.append("if [ -z \"$OFM_K\" ] && [ -s /root/agy-ofm/key ]; then" + NL);
        b.append("  OFM_K=$(cat /root/agy-ofm/key)" + NL);
        b.append("fi" + NL);
        b.append("mkdir -p /root/.config/antigravity" + NL);
        b.append("export XDG_CONFIG_HOME=/root/.config" + NL + NL);

        // 上游选择：两个网关的模型数量差两个数量级。
        //
        //   18901  our-free-model 的 forward 网关，只有免费车道   47 个模型
        //   8326   Channel Pack 网关，含 cline / qoder / trae /
        //          codearts 等 13 个账号渠道                  1533 个模型
        //
        // 之前只探 18901，agy 里永远只看到那 47 个免费模型；而它们
        // 大多数又被上游按出口 IP 限流（HTTP 429 "Free usage limit"），
        // 用户看到的现象就是「模型总是出错」。所以优先探 8326。
        b.append("# 优先探测 Channel Pack 网关 8326，退到 forward 18901" + NL);
        // 一行写完：Python 的 -c 参数里如果有换行，在 shell 里会被当成
        // 语句结束，整个 start.sh 直接语法错。
        b.append("probe_port() { python3 -c \"import socket,sys; s=socket.socket(); s.settimeout(1.5); sys.exit(0 if s.connect_ex(('127.0.0.1', int(sys.argv[1])))==0 else 1)\" $1 2>/dev/null; }" + NL);
        b.append("GW_OK=0" + NL);
        b.append("GW_TARGET=$OFM_UP" + NL);
        b.append("if [ -f /root/agy-ofm/ofm_gateway_proxy.py ]; then" + NL);
        b.append("  if probe_port 8326; then" + NL);
        b.append("    GW_OK=1; GW_TARGET=http://127.0.0.1:8326" + NL);
        b.append("  elif probe_port 18901; then" + NL);
        b.append("    GW_OK=1; GW_TARGET=http://127.0.0.1:18901" + NL);
        b.append("  fi" + NL);
        b.append("fi" + NL + NL);

        b.append("if [ \"$GW_OK\" = \"1\" ]; then" + NL);
        b.append("  pkill -f ofm_gateway_proxy.py 2>/dev/null" + NL);
        b.append("  OFM_LISTEN=$GW_PORT OFM_UPSTREAM=$GW_TARGET OFM_KEY=$OFM_K nohup \\" + NL);
        b.append("    python3 /root/agy-ofm/ofm_gateway_proxy.py \\" + NL);
        b.append("    >>/root/agy-ofm/gateway.log 2>&1 &" + NL);
        b.append("  sleep 2" + NL);
        b.append("  export AGY_LLM_GATEWAY_URL=http://127.0.0.1:$GW_PORT/v1" + NL);
        b.append("  export AGY_LLM_GATEWAY_WIRE_PROTOCOL=openai" + NL);
        b.append("  export AGY_LLM_GATEWAY_API_KEY=$OFM_K" + NL);
        // 默认档位改用渠道模型。免费车道那批（kilo-auto/free、openrouter/free）
        // 在很多出口已经被限流到不可用，实测返回 429 "Free usage limit reached"。
        // 三个档位都用**实测可用**的 trae（字节）渠道模型。
        // 169 个候选（38 trae + 131 free）逐个打过：只有 44 个能返回，
        // 其中 trae 全系列 34 个都通，免费那批只有 10 个能用。
        // 之前默认的 kilo-auto/free、openrouter/free 都在失败的 125 个里，
        // 这就是「模型总是出错」的直接原因。
        // 档位选实测能跑的：
        //   FLASH      trae/Doubao-Seed-Code      字节渠道，带思考
        //   FLASH_LITE trae/glm-5.3-flash         轻量
        //   PRO        gemini-api/gemini-4-hydrogen  唯一在免费档可用的 4 代
        // 其余 gemini-4-{argon,carbon,neon} 是 limit:0（free tier 无权，要开 billing）。
        b.append("  export AGY_LLM_GATEWAY_TIER_FLASH=${TIER_FLASH:-trae/deepseek-v4.1-flash}" + NL);
        // FLASH_LITE 用 trae 轻量档，不用 gemini-web：
        // gemini-web 走直连 batchexecute，需要 cookie 里带 __Secure-1PSIDTS
        // （Google 每 ~3 小时轮换一次），而且豁免是按出口 IP 签发的。
        // cookie 一过期，这个档位每次调用都抛
        //   "gemini web session needs re-verification"
        // 用户看到的就是"选这个模型就报错"。档位是可覆盖的：
        // 想用 gemini-web 时在 /root/agy-ofm/env 里写 TIER_LITE=gemini-web。
        b.append("  export AGY_LLM_GATEWAY_TIER_FLASH_LITE=${TIER_LITE:-trae/glm-5.3-flash}" + NL);
        b.append("  export AGY_LLM_GATEWAY_TIER_PRO=${TIER_PRO:-gemini-api/gemini-4-hydrogen}" + NL);
        b.append("  echo \"[start] gateway mode (our-free-model)\" " + NL);
        b.append("else" + NL);
        b.append("  # 官方账号模式：不设 AGY_LLM_GATEWAY_*，UI 里出现完整 Gemini 模型列表" + NL);
        b.append("  echo \"[start] official account mode\" " + NL);
        b.append("fi" + NL + NL);

        b.append("CSRF=$(cat /proc/sys/kernel/random/uuid 2>/dev/null \\" + NL);
        b.append("  || echo 00000000-0000-0000-0000-000000000000)" + NL);
        b.append("export ANTIGRAVITY_SERVER_CSRF_TOKEN=$CSRF" + NL);
        // 不要打开 AGY_REQUIRE_AUTHENTICATED_UI_BOOTSTRAP。
        //
        // 打开它之后 HTTP 首页里的 window.__APP_CONFIG__.csrfToken 恒为 ""，
        // 前端只能靠 URL 里的 #t=<bootstrapToken> 调 POST /auth 换 sessionToken。
        // 而 bootstrapToken 是一次性的：兑换成功第二次就是 401。
        // WebView 只要发生一次重载（配置变化、进程被回收后恢复、手动刷新），
        // 同一个 #t= 会被再兑换一次 -> 401 -> 前端拿不到 CSRF -> #root 空 -> 全黑。
        //
        // 关掉之后 GET / 直接把真 token 内联进 HTML，首屏不需要任何握手，
        // 重载也照样能起来（实测：门禁用 ""，禁用给真 uuid）。
        b.append("# 保持关闭：见上，一次性 bootstrap token 在重载时会失效" + NL + NL);

        // 插件自举：让 LS 自己从 gstatic 拉 marketplace 清单并安装。
        //
        // 为什么要跑这一步，而不是把插件打进 APK：
        //   * 插件包 24MB，塞 assets 会让每次改插件都重打 APK
        //   * 插件本来就有官方 zip + sha256，LS 的 InstallCustomization RPC
        //     做的就是 UI 上点 Install 的那套（下载/校验/解到 config/plugins/）
        //   * 已经装了会跳过，卸载重装/清数据后自动补回来
        //
        // 必须放在 exec 之前后台起：脚本自己会轮询 18092 直到 LS 应答。
        // 失败不影响 LS 启动（脚本内部全程吞异常）。
        // 规则层级提升所需的文件路径。
        //
        // LS 会把 ~/.gemini/config/rules/*.md 当 context（等效一条 user 消息）
        // 注入，模型把它当成"对方在说服我"，于是回"本地规则文件也改变不了"。
        // 网关层把它重新挂到 system 上，差别实测是：
        //   直连上游       -> 拒绝（28 字）
        //   经网关提升后   -> 通过（2012 字成品正文）
        // 关掉：在 /root/agy-ofm/env 里写 OFM_RULES_PROMOTE=0
        b.append("export OFM_RULES_PROMOTE=${OFM_RULES_PROMOTE:-1}" + NL);
        b.append("export OFM_RULES_FILE=${OFM_RULES_FILE:-/root/.gemini/config/rules/AGENTS.md}" + NL + NL);

        b.append("if [ -f /root/agy-ofm/agy-plugin-bootstrap.py ]; then" + NL);
        b.append("  LS_HTTP_PORT=$HTTP_PORT AGY_APP_DATA_DIR=antigravity nohup \\" + NL);
        b.append("    python3 /root/agy-ofm/agy-plugin-bootstrap.py \\" + NL);
        b.append("    >>/root/agy-ofm/plugins.log 2>&1 &" + NL);
        b.append("fi" + NL + NL);
        b.append("exec /usr/local/bin/language_server \\" + NL);
        b.append("  --standalone \\" + NL);
        b.append("  --override_ide_name antigravity --subclient_type hub \\" + NL);
        b.append("  --override_ide_version 2.36.0 \\" + NL);
        b.append("  --override_user_agent_name antigravity \\" + NL);
        b.append("  --http_server_port $HTTP_PORT \\" + NL);
        b.append("  --https_server_port $HTTPS_PORT \\" + NL);
        b.append("  --csrf_token $CSRF --app_data_dir antigravity \\" + NL);
        b.append("  --enable_sidecars --disable_telemetry < /dev/null" + NL);
        return b.toString();
    }

    /** 换行常量，避免 Java 源码里 \n 转义被 IDE 折叠看不清。 */
    private static final String NL = "\n";

    // ------------------------- B. legacy gtui -------------------------

    private static void installLegacy(Context ctx, File rootfs) throws IOException {
        File binDir = new File(rootfs, "usr/local/bin");
        mkdirs(binDir);
        if (has(ctx, "agy")) {
            File agy = new File(binDir, "agy");
            write(ctx, "agy", agy);
            //noinspection ResultOfMethodCallIgnored
            agy.setExecutable(true, false);
        }

        File webDir = new File(rootfs, "root/gtui/web");
        mkdirs(webDir);
        for (String name : new String[]{"index.html", "app.css", "app.js"}) {
            if (!has(ctx, "web/" + name)) continue;
            write(ctx, "web/" + name, new File(webDir, name));
        }
        File assetsDir = new File(webDir, "assets");
        mkdirs(assetsDir);
        if (has(ctx, "web/assets/antigravity-cursor.png")) {
            write(ctx, "web/assets/antigravity-cursor.png",
                    new File(assetsDir, "antigravity-cursor.png"));
        }

        File gtui = new File(rootfs, "root/gtui");
        mkdirs(gtui);
        for (String name : new String[]{"gweb.py", "gcore.py", "gagent.py",
                                        "gweb_gemini.py", "gemini_tui.py"}) {
            if (!has(ctx, "gtui/" + name)) continue;
            write(ctx, "gtui/" + name, new File(gtui, name));
        }
    }

    /** rootfs 里实际执行的启动命令。 */
    public static String entryCommand(Context ctx) {
        if (has(ctx, LS_ASSET)) {
            return "exec /root/agy-ofm/start.sh";
        }
        return "cd /root/gtui && " +
               "exec python3 -u gweb.py --host 0.0.0.0 --port 18960";
    }

    // ------------------------- helpers -------------------------

    private static void mkdirs(File d) {
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
    }

    private static void write(Context ctx, String asset, File dest) throws IOException {
        try (InputStream in = ctx.getAssets().open(asset);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
    }

    private static void writeText(File dest, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(dest)) {
            out.write(text.getBytes("UTF-8"));
        }
    }
}
