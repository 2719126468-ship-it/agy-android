#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
agy-plugin-bootstrap.py —— 让 language_server 自己装插件。

为什么不用把插件打进 APK：
  插件是 zip 包，从 https://www.gstatic.com/antigravity/*/marketplace.json 分发，
  sha256 校验 + 自动解到 ~/.gemini/config/plugins/<name>/。打包轮子（38MB 的
  agy-plugins.tar.gz）会：APK 膨胀、插件永远停在打包那天、卸载重装要重解一次。

  language_server 自己就有 InstallCustomization RPC，做的事和 UI 上点
  "Install" 完全一样（下载 zip -> 校验 -> 解包 -> 注册）。所以正确做法是：
  启动后调一遍 RPC，已经装的跳过，浏览器重装也自动回来。

依赖（缺一个就静默放弃，不阻断 agy 启动）：
  - LS 的 HTTP 端口在听
  - ~/.gemini/antigravity/daemon/hub_<port>.json 里能读到 csrfToken
  - /etc/ssl/certs/ca-certificates.crt 存在（Go 只认这一个文件，见 build-rootfs.sh）

用法：
  python3 agy-plugin-bootstrap.py            # 按内置清单补齐
  python3 agy-plugin-bootstrap.py --list     # 只打印清单
  python3 agy-plugin-bootstrap.py --force    # 已装的也重装（升级用）
"""
import json
import os
import ssl
import sys
import time
import urllib.error
import urllib.request

PORT = int(os.environ.get("LS_HTTP_PORT", "18092"))
APP_DATA = os.environ.get("AGY_APP_DATA_DIR", "antigravity")
HOME = os.environ.get("HOME", "/root")
DAEMON = os.path.join(HOME, ".gemini", APP_DATA, "daemon")
CONFIG = os.path.join(HOME, ".gemini", "config", "plugins")
STATE = os.path.join(HOME, ".gemini", "config", ".plugin-bootstrap.json")
LOG = os.path.join(HOME, "agy-ofm", "plugins.log")

# 清单分三档：
#   core    开箱即用，不依赖任何第三方账号
#   dev     开发向，多数也不需要登录（需要的时候插件自己会提示）
#   opt-in  要账号/付费，默认不装，列在这里方便 --only 单独装
CATALOG = {
    "core": [
        # Google 官方，纯文档/知识检索，无需登录
        ("antigravity-plugins-official/plugin/google-developer-knowledge", "Google Developer Knowledge"),
        ("antigravity-plugins-official/plugin/modern-web-guidance-plugin", "Modern Web Guidance"),
        ("antigravity-plugins-official/plugin/gemini-api", "Gemini API"),
        ("antigravity-plugins-official/plugin/google-antigravity-sdk", "Google Antigravity SDK"),
        ("antigravity-plugins-official/plugin/chrome-devtools-plugin", "Chrome DevTools"),
        ("antigravity-plugins-official/plugin/android-cli-plugin", "Android CLI"),
        # 第三方但免费、免登录
        ("antigravity-plugins-partners/plugin/context7", "Context7"),
        ("antigravity-plugins-partners/plugin/qodo", "Qodo"),
    ],
    "dev": [
        ("antigravity-plugins-official/plugin/google-cloud-developer", "Google Cloud Developer"),
        ("antigravity-plugins-official/plugin/data-agent-kit-plugin", "Data Agent Kit"),
        ("antigravity-plugins-partners/plugin/postman", "Postman"),
        ("antigravity-plugins-partners/plugin/sentry", "Sentry"),
        ("antigravity-plugins-partners/plugin/cloudflare", "Cloudflare"),
        ("antigravity-plugins-partners/plugin/neo4j", "Neo4j"),
    ],
    "opt-in": [
        ("antigravity-plugins-partners/plugin/linear", "Linear"),
        ("antigravity-plugins-partners/plugin/notion", "Notion"),
        ("antigravity-plugins-partners/plugin/figma", "Figma"),
        ("antigravity-plugins-partners/plugin/stripe", "Stripe"),
        ("antigravity-plugins-official/plugin/firebase", "Firebase"),
        ("antigravity-plugins-partners/plugin/browse", "Browserbase"),
        ("antigravity-plugins-partners/plugin/mongodb-atlas", "MongoDB Atlas"),
    ],
}
DEFAULT_TIERS = ("core", "dev")
# 全部 14 个实测可从公网装成功（2026-11-29，出口 173.244.x，CA 束 150 张）。
# 单次耗时 1~20 秒，总约 90 秒；下载走 gstatic，无鉴权，不依赖 Google 账号。


def log(msg):
    line = time.strftime("[%H:%M:%S] ") + msg
    print(line, flush=True)
    try:
        os.makedirs(os.path.dirname(LOG), exist_ok=True)
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def csrf():
    """从发现文件里读 token。文件名用 http 端口。"""
    if not os.path.isdir(DAEMON):
        return None
    cand = [os.path.join(DAEMON, "hub_%d.json" % PORT)]
    try:
        cand += [os.path.join(DAEMON, n) for n in os.listdir(DAEMON)]
    except Exception:
        pass
    for p in cand:
        if not os.path.isfile(p):
            continue
        try:
            with open(p, encoding="utf-8") as f:
                d = json.load(f)
        except Exception:
            continue
        t = d.get("csrfToken") or d.get("csrf_token")
        if t:
            return t
    return None


def rpc(method, payload, tok, timeout=180):
    url = "http://127.0.0.1:%d/exa.language_server_pb.LanguageServerService/%s" % (PORT, method)
    body = json.dumps(payload).encode()
    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Content-Type", "application/json")
    req.add_header("Connect-Protocol-Version", "1")
    if tok:
        req.add_header("x-codeium-csrf-token", tok)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors="replace")[:300]
        raise RuntimeError("HTTP %d %s" % (e.code, raw))
    except Exception as e:
        raise RuntimeError(str(e))


def wait_ls(deadline=120):
    end = time.time() + deadline
    while time.time() < end:
        try:
            with urllib.request.urlopen("http://127.0.0.1:%d/" % PORT, timeout=3) as r:
                if r.status == 200:
                    return True
        except Exception:
            pass
        time.sleep(2)
    return False


def installed_names(tok):
    try:
        d = rpc("GetAllPlugins", {"workspaceUris": []}, tok, timeout=60)
    except Exception as e:
        log("GetAllPlugins failed: %s" % e)
        return set()
    return {p.get("name") for p in d.get("plugins", []) if p.get("name")}


def main():
    argv = sys.argv[1:]
    if "--list" in argv:
        for tier, items in CATALOG.items():
            print("[%s]" % tier)
            for pid, name in items:
                print("  %-70s %s" % (pid, name))
        return 0

    force = "--force" in argv
    only = None
    if "--only" in argv:
        i = argv.index("--only")
        only = argv[i + 1] if i + 1 < len(argv) else None

    if not wait_ls():
        log("LS 没在 %d 上应答，跳过插件安装" % PORT)
        return 0

    tok = csrf()
    if not tok:
        log("读不到 csrfToken（%s），跳过" % DAEMON)
        return 0

    have = installed_names(tok)
    log("已装 %d 个：%s" % (len(have), ", ".join(sorted(have)) or "-"))

    todo = []
    if only:
        for items in CATALOG.values():
            for pid, name in items:
                if name == only or pid.endswith("/" + only):
                    todo.append((pid, name))
    else:
        for tier in DEFAULT_TIERS:
            todo.extend(CATALOG.get(tier, []))

    ok = skip = fail = 0
    for pid, name in todo:
        if name in have and not force:
            skip += 1
            continue
        t0 = time.time()
        try:
            r = rpc("InstallCustomization", {"id": pid}, tok)
            if r.get("success"):
                ok += 1
                log("OK   %-32s %s (%.1fs)" % (name, r.get("installDir") or "", time.time() - t0))
            else:
                fail += 1
                log("FAIL %-32s %s" % (name, json.dumps(r, ensure_ascii=False)[:200]))
        except Exception as e:
            fail += 1
            log("ERR  %-32s %s" % (name, e))

    log("完成：新装 %d，已存在 %d，失败 %d" % (ok, skip, fail))
    try:
        with open(STATE, "w", encoding="utf-8") as f:
            json.dump({"ts": int(time.time()), "installed": ok, "skipped": skip,
                       "failed": fail, "port": PORT}, f)
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
