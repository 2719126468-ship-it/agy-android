#!/usr/bin/env python3
"""ofm_gateway_proxy.py — 把 agy language_server 的 OpenAI 网关流量接到
dsh-our-free-model (127.0.0.1:18901)。

用 AGY_LLM_GATEWAY_URL / AGY_LLM_GATEWAY_WIRE_PROTOCOL=openai 时，
LS 会:
  1) GET  <gw>/v1/models          → 模型目录（Tier 3 gateway discovery）
  2) POST <gw>/v1/chat/completions→ 真正推理

实测 LS 会挑目录里的第一个模型。OpenCode 系通道在本出口被限流（429），
所以本代理做两件事:
  * /v1/models 只返回健康 lane（Kilo / OpenRouter / Kimi 等），让 LS 默认选中能跑的
  * chat/completions 遇到 429/404/502 自动按 LANES 顺序 failover
"""
import json, os, time, urllib.request, urllib.error, http.server, socketserver

UPSTREAM = os.environ.get("OFM_UPSTREAM", "http://127.0.0.1:18901")
OFM_KEY  = os.environ.get("OFM_KEY", "ofm-zh-E2Bhnae2YhCKYY7XENtoWOLPW7OHH")
LISTEN   = int(os.environ.get("OFM_LISTEN", "18950"))
LOG      = os.environ.get("OFM_LOG", "/data/data/com.termux/files/home/agy-android/.ofm-gateway.log")

# 可用通道（按优先级）。agy 只会看到这些。
LANES = [x for x in os.environ.get(
    "OFM_LANES",
    "kilo-auto/free,openrouter/free,moonshotai/kimi-k3.1-pro,"
    "baidu/ernie-5.5-flash-preview:free,recursive/flint-v1.0:free,"
    "nvidia/nemotron-3.5-super-vl:free,particle-ai/particle-1:free,"
    "liquid/lfm-3.1-1.7b:free"
).split(",") if x]

CTX = int(os.environ.get("OFM_CTX", "200000"))


def log(*a):
    line = " ".join(str(x) for x in a)
    print(line, flush=True)
    try:
        with open(LOG, "a") as f:
            f.write(line + "\n")
    except Exception:
        pass


def catalog():
    ts = int(time.time())
    return {
        "object": "list",
        "data": [{
            "id": m, "object": "model", "created": ts,
            "owned_by": "our-free-model", "context_window": CTX,
        } for m in LANES],
    }


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    # ---------- helpers ----------
    def _send(self, code, body: bytes, ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _upstream(self, path, body, model=None, stream=False):
        cfg = {}
        payload = body
        if body and model is not None:
            try:
                j = json.loads(body)
                j["model"] = model
                cfg = j
                payload = json.dumps(j).encode()
            except Exception:
                pass
        req = urllib.request.Request(UPSTREAM + path, data=payload, method="POST")
        req.add_header("Content-Type", "application/json")
        req.add_header("Authorization", "Bearer " + OFM_KEY)
        req.add_header("x-goog-api-key", OFM_KEY)
        return urllib.request.urlopen(req, timeout=600), cfg

    # ---------- routes ----------
    def do_GET(self):
        p = self.path
        if p.rstrip("/").endswith("/v1/models") or p.rstrip("/") == "/models":
            body = json.dumps(catalog()).encode()
            log(f"[{time.strftime('%H:%M:%S')}] GET {p} -> catalog({len(LANES)})")
            return self._send(200, body)
        log(f"[{time.strftime('%H:%M:%S')}] GET {p} (passthrough)")
        try:
            r = urllib.request.urlopen(urllib.request.Request(
                UPSTREAM + p, headers={"Authorization": "Bearer " + OFM_KEY}), timeout=60)
            self._send(r.status, r.read(), r.headers.get("Content-Type", "application/json"))
        except Exception as e:
            self._send(502, json.dumps({"error": str(e)}).encode())

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n) if n else b""
        path = self.path
        want = None
        try:
            want = json.loads(body).get("model")
        except Exception:
            pass
        # 候选：先试想要的，再按 LANES 顺序
        tried, last_err, resp = [], None, None
        order = ([want] if want else []) + [m for m in LANES if m != want]
        for model in order:
            tried.append(model)
            try:
                resp, cfg = self._upstream(path, body, model=model)
                last_err = None
                break
            except urllib.error.HTTPError as e:
                last_err = (e.code, e.read()[:200])
                log(f"  [{model}] HTTP {e.code} — failover")
                if e.code not in (429, 404, 500, 502, 503):
                    body_e = last_err[1]
                    return self._send(e.code, body_e)
            except Exception as e:
                last_err = ("exc", repr(e)[:200])
                log(f"  [{model}] {e!r} — failover")
        if resp is None:
            log(f"  all lanes failed: {tried}")
            return self._send(429, json.dumps({"error": {
                "message": f"all lanes exhausted: {last_err}", "type": "rate_limit_error"}}).encode())

        used = tried[-1]
        ctype = resp.headers.get("Content-Type", "application/json")
        is_stream = "text/event-stream" in ctype
        log(f"[{time.strftime('%H:%M:%S')}] POST {path} model={want} -> {used} stream={is_stream}")
        if is_stream:
            self.send_response(resp.status)
            self.send_header("Content-Type", ctype)
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            try:
                while True:
                    chunk = resp.read(1024)
                    if not chunk:
                        break
                    self.wfile.write(b"%x\r\n%s\r\n" % (len(chunk), chunk))
                    self.wfile.flush()
            except Exception as e:
                log(f"  stream error {e!r}")
            try:
                self.wfile.write(b"0\r\n\r\n")
            except Exception:
                pass
        else:
            data = resp.read()
            self._send(resp.status, data, ctype)


class S(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    log(f"ofm gateway proxy {LISTEN} -> {UPSTREAM}")
    log(f"lanes: {LANES}")
    S(("127.0.0.1", LISTEN), H).serve_forever()
