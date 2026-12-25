#!/usr/bin/env python3
"""Fake OpenAI-compatible HTTPS server for Vorv emulator passes.

Listens on 0.0.0.0:8443 with the emulator test certificate. The mode is read
from FAKE_MODE_FILE (default /tmp/fake_openai_mode.json) on every request, or
from an explicit @MODE:<name>@ token in the latest user message.

Supported modes: normal, http_401, http_403, http_404, http_429, http_429_daily,
http_500, http_503, empty_body, nonjson, truncated_json, empty_reply,
token_cut, huge_reply, slow_stream, mid_disconnect_once, mid_disconnect_always,
missing_done_with_finish, missing_done_no_finish, bad_tool_arguments,
tool_loop, unknown_tool, tool_cut_sse, tool_cut_json, tool_400_retry,
probe_401, probe_403, probe_429, probe_500, probe_empty, probe_nonjson,
probe_truncated, probe_model_empty, models_401, models_empty, models_nonjson.
"""
import json
import os
import re
import socket
import ssl
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOG = os.environ.get("FAKE_OPENAI_LOG", "/tmp/fake_openai.log")
MODE_FILE = os.environ.get("FAKE_MODE_FILE", "/tmp/fake_openai_mode.json")
CERT = os.environ.get("FAKE_OPENAI_CERT", "/tmp/fake-openai.crt")
KEY = os.environ.get("FAKE_OPENAI_KEY", "/tmp/fake-openai.key")
MODEL = "fake-vorv-1"
LOCK = threading.Lock()
STATE = {"mode": None, "count": 0}


def log(msg):
    with LOCK:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S ") + msg + "\n")


def mode_from_file():
    try:
        with open(MODE_FILE, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            return data
        return {"mode": str(data or "normal")}
    except Exception:
        return {"mode": "normal"}


def mode_from_messages(messages):
    last_user = None
    for m in reversed(messages):
        if isinstance(m, dict) and m.get("role") == "user":
            last_user = str(m.get("content") or "")
            break
    if last_user:
        hit = re.search(r"@MODE:([a-z0-9_]+)@", last_user)
        if hit:
            return {"mode": hit.group(1)}
    return None


def get_mode(messages=None):
    cfg = mode_from_messages(messages or []) or mode_from_file()
    name = str(cfg.get("mode") or "normal")
    with LOCK:
        if STATE["mode"] != name:
            STATE["mode"] = name
            STATE["count"] = 0
        STATE["count"] += 1
        count = STATE["count"]
    return cfg, name, count


def reset_mode_counter(name):
    with LOCK:
        if STATE["mode"] != name:
            STATE["mode"] = name
            STATE["count"] = 0


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt, *args):
        pass

    def _raw(self, data, code=200, ctype="application/json"):
        if isinstance(data, str):
            data = data.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            self.wfile.write(data)
            self.wfile.flush()
        except Exception as e:
            log("  client gone while writing: " + repr(e))

    def _json(self, obj, code=200):
        self._raw(json.dumps(obj), code=code)

    def _err(self, code, msg):
        self._json({"error": {"message": msg, "type": "fake_error", "code": code}}, code=code)

    def _sse_headers(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()

    def _sse(self, obj):
        self.wfile.write(("data: " + json.dumps(obj, ensure_ascii=False) + "\n\n").encode("utf-8"))
        self.wfile.flush()

    def _chunk(self, model, delta, finish=None):
        return {
            "id": "chatcmpl-fake",
            "object": "chat.completion.chunk",
            "created": int(time.time()),
            "model": model,
            "choices": [{"index": 0, "delta": delta, "finish_reason": finish}],
        }

    def do_GET(self):
        log("GET " + self.path + " host=" + str(self.headers.get("Host", "")))
        cfg, m, count = get_mode([])
        models_mode = str(cfg.get("models_mode") or "normal")
        if self.path.rstrip("/").endswith("/models"):
            if models_mode == "models_401":
                self._err(401, "invalid api key")
                return
            if models_mode == "models_empty":
                self._json({"object": "list", "data": []})
                return
            if models_mode == "models_nonjson":
                self._raw("<html>not json</html>", ctype="text/html")
                return
            self._json({"object": "list", "data": [
                {"id": MODEL, "object": "model", "owned_by": "local-fake"},
                {"id": "fake-vorv-2", "object": "model", "owned_by": "local-fake"},
                {"id": "nvidia/nemotron-3-ultra-550b-a55b", "object": "model", "owned_by": "local-fake"},
            ]})
            return
        self._err(404, "not found")

    def do_POST(self):
        try:
            n = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(n) if n else b""
            body = json.loads(raw.decode("utf-8")) if raw else {}
        except Exception as e:
            self._err(400, "bad json: " + str(e))
            return
        path = self.path.split("?")[0]
        host = str(self.headers.get("Host", ""))
        auth = self.headers.get("Authorization", "")
        messages = body.get("messages") or []
        model = body.get("model") or MODEL
        tools = body.get("tools") or []
        stream = bool(body.get("stream"))
        cfg, mode, count = get_mode(messages)
        log(f"POST {path} host={host} auth={'present' if auth else 'none'} len={len(raw)} "
            f"stream={stream} model={model} mode={mode} count={count}")
        if path.endswith("/embeddings"):
            inputs = body.get("input", [])
            if isinstance(inputs, str):
                inputs = [inputs]
            data = [{"object": "embedding", "index": i,
                     "embedding": [0.1 * ((i + j) % 7 + 1) for j in range(8)]}
                    for i, _ in enumerate(inputs)]
            self._json({"object": "list", "data": data, "model": model})
            return
        if not path.endswith("/chat/completions"):
            self._err(404, "unknown path " + path)
            return
        last = messages[-1] if messages else {}
        role = last.get("role", "")
        content = last.get("content") or ""
        if not isinstance(content, str):
            content = json.dumps(content)
        log(f"  role={role} content={content[:220]!r} tools={len(tools)}")

        # Provider-specific behavior can be keyed on Host for pool tests.
        if host.startswith("integrate.api.nvidia.com") and mode not in ("normal",):
            pass

        # Setup probes: no tools, exact VORV_KEY_OK ask.
        if role != "tool" and "VORV_KEY_OK" in content:
            self._probe(model, mode, stream)
            return

        # Mode behavior that applies to every chat call.
        if mode in ("http_401", "http_403", "http_404", "http_429", "http_500", "http_503"):
            code = int(mode.split("_")[1])
            self._err(code, f"forced HTTP {code} failure")
            return
        if mode == "http_429_daily":
            self._err(429, "quota exceeded for today (per day limit)")
            return
        if mode == "tool_400_retry" and tools:
            self._err(400, "tools are not supported by this endpoint")
            return
        if mode == "python_tool" and tools and role == "user":
            self._tool_call(
                model, stream, "python_exec",
                json.dumps({
                    "code": "print(4)",
                    "plan": {
                        "what": "Print four", "why": "Check python", "touches": "Nothing",
                        "can_go_wrong": "Nothing", "proof": "Prints four",
                    },
                }),
                finish="tool_calls",
            )
            return
        if mode == "empty_body":
            self._raw(b"", ctype="application/json")
            return
        if mode == "nonjson":
            self._raw("<html><body>gateway page, not JSON</body></html>", ctype="text/html")
            return
        if mode == "truncated_json":
            self._raw('{"id":"chatcmpl-cut","choices":[{"message":{"role":"assistant","content":"half',
                      ctype="application/json")
            return
        if mode == "empty_reply":
            self._send_completion(model, stream, "", finish="stop")
            return
        if mode == "token_cut":
            self._send_completion(model, stream, "First half of a long answer cut off at the token ceiling",
                                  finish="length")
            return
        if mode == "huge_reply":
            text = " ".join(f"word{i}" for i in range(1, 1801))
            self._send_completion(model, stream, text)
            return
        if mode == "slow_stream":
            self._slow_stream(model)
            return
        if mode == "stall_before_first":
            self._stall_stream(model, before_tokens=True)
            return
        if mode == "stall_after_tokens":
            self._stall_stream(model, before_tokens=False)
            return
        if mode == "tail_pause":
            self._tail_pause_stream(model)
            return
        if mode == "mid_disconnect_then_slow":
            if count > 1:
                self._slow_stream(model, prefix="RECOVERED-TOKEN ", count=6, delay=0.5)
                return
            self._abrupt_stream(model)
            return
        if mode in ("mid_disconnect_once", "mid_disconnect_always"):
            if mode == "mid_disconnect_once" and count > 1:
                self._send_completion(model, stream, "Recovered answer after the dropped stream.")
                return
            self._abrupt_stream(model)
            return
        if mode == "missing_done_with_finish":
            self._finish_no_done(model, with_finish=True)
            return
        if mode == "missing_done_no_finish":
            self._abrupt_stream(model, graceful=True)
            return
        if mode == "bad_tool_arguments":
            self._tool_call(model, stream, "js_exec", '{"code":', finish="tool_calls")
            return
        if mode == "unknown_tool":
            self._tool_call(model, stream, "nonesuch_tool", '{"x":1}', finish="tool_calls")
            return
        if mode == "tool_loop":
            self._tool_call(model, stream, "js_exec", json.dumps({"code": "console.log('loop')"}),
                            finish="tool_calls")
            return
        if mode == "tool_cut_sse":
            self._tool_call(model, stream, "js_exec", '{"code":"console.log(1', finish="length")
            return
        if mode == "tool_cut_json":
            self._tool_call(model, False, "js_exec", '{"code":"console.log(1', finish="length")
            return

        if role == "tool":
            tool_text = content.strip()
            tool_name = ""
            for m in reversed(messages[:-1]):
                if m.get("role") == "assistant" and m.get("tool_calls"):
                    try:
                        tool_name = m["tool_calls"][0]["function"]["name"]
                    except Exception:
                        pass
                    break
            if tool_name == "memory_recall":
                text = tool_text[:1500]
            else:
                text = f"Done. {tool_name or 'the tool'} returned: {tool_text[:1200]}"
            self._send_completion(model, stream, text)
            return

        # User turns: explicit tool marker in the prompt.
        marker = None
        for m in reversed(messages):
            if isinstance(m, dict) and m.get("role") == "user":
                marker = str(m.get("content") or "")
                break
        current = marker or ""
        if "[New message]" in current:
            current = current.split("[New message]", 1)[1].strip()
            # Judge only the new message, like the app's own heuristic: the
            # knowledge-web / project sections appended after it can contain
            # old numbers (17, 23) and tool words from earlier turns.
            for marker in ("\n\n[Knowledge web", "\n\n## Interrupted task", "\n\n## Project"):
                cut = current.find(marker)
                if cut >= 0:
                    current = current[:cut]
            current = current.strip()
        if current and "RUN_TOOL::" in current and role == "user":
            hit = re.search(r"RUN_TOOL::([A-Za-z0-9_]+)::(\{.*\})(?:\s|$)", current)
            if hit:
                name, args = hit.group(1), hit.group(2)
                if not tools:
                    self._send_completion(model, stream, "No tools were offered in this request.")
                    return
                self._tool_call(model, stream, name, args, finish="tool_calls")
                return
            hit2 = re.search(r"RUN_TOOL_BADJSON::([A-Za-z0-9_]+)::", current)
            if hit2:
                self._tool_call(model, stream, hit2.group(1), '{"x":', finish="tool_calls")
                return

        if role == "user":
            low = current.lower()
            if ("tool" in low or "js_exec" in low) and ("17" in current or "23" in current) and tools:
                self._tool_call(model, stream, "js_exec",
                                json.dumps({"code": "console.log(17 * 23)"}), finish="tool_calls")
                return
            if "second" in low:
                text = "Second reply on the real screen: the chat accepted a second message right after the first answer."
            elif "hello" in low:
                text = ("Hello Zedmin. This is a full deterministic answer from the local fake OpenAI server.\n"
                        "The signed app sent the prompt, parsed this reply, and drew it on the Android screen.\n"
                        "Cloud route: local fake server through the emulator host.")
            else:
                text = "Fake server reply to: " + current[:160]
            self._send_completion(model, stream, text)
            return

        self._send_completion(model, stream, "Fake server fallback reply.")

    def _probe(self, model, mode, stream):
        if mode == "probe_401":
            self._err(401, "invalid api key")
            return
        if mode == "probe_403":
            self._err(403, "forbidden key")
            return
        if mode == "probe_429":
            self._err(429, "rate limit exceeded")
            return
        if mode == "probe_500":
            self._err(500, "provider exploded")
            return
        if mode == "probe_empty":
            self._send_completion(model, stream, "", finish="stop")
            return
        if mode == "probe_nonjson":
            self._raw("SERVICE OK", ctype="text/plain")
            return
        if mode == "probe_truncated":
            self._raw('{"choices":[{"message":{"role":"assistant","content":"VORV', ctype="application/json")
            return
        if mode == "probe_stall_body":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", "200")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.flush()
            time.sleep(40)
            self.wfile.write(b'{"choices":[{"message":{"content":"VORV_KEY_OK"}}]}')
            self.wfile.flush()
            return
        if mode == "probe_model_empty" and model == MODEL:
            self._send_completion(model, stream, "", finish="stop")
            return
        if mode == "probe_model_empty":
            self._send_completion(model, stream, "VORV_KEY_OK", finish="stop")
            return
        self._send_completion(model, stream, "VORV_KEY_OK")

    def _send_completion(self, model, stream, text, finish="stop"):
        if not stream:
            self._json({"id": "chatcmpl-fake", "object": "chat.completion",
                        "created": int(time.time()), "model": model,
                        "choices": [{"index": 0,
                                     "message": {"role": "assistant", "content": text},
                                     "finish_reason": finish}],
                        "usage": {"prompt_tokens": 20, "completion_tokens": len(text.split()),
                                  "total_tokens": 20 + len(text.split())}})
            return
        try:
            self._sse_headers()
            words = text.split(" ")
            step = 4
            for i in range(0, len(words), step):
                piece = " ".join(words[i:i + step]) + (" " if i + step < len(words) else "")
                self._sse(self._chunk(model, {"content": piece}))
                time.sleep(0.04)
            self._sse(self._chunk(model, {}, finish))
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            log("  SSE text complete")
        except Exception as e:
            log("  SSE text client gone: " + repr(e))

    def _tool_call(self, model, stream, name, args, finish="tool_calls"):
        call = {"id": "call_" + name + "_1", "type": "function",
                "function": {"name": name, "arguments": args}}
        if not stream:
            self._json({"id": "chatcmpl-tool", "object": "chat.completion",
                        "created": int(time.time()), "model": model,
                        "choices": [{"index": 0,
                                     "message": {"role": "assistant", "content": None,
                                                 "tool_calls": [call]},
                                     "finish_reason": finish}]})
            return
        try:
            self._sse_headers()
            self._sse(self._chunk(model, {"tool_calls": [
                {"index": 0, "id": call["id"], "type": "function",
                 "function": {"name": name, "arguments": args}}]}))
            self._sse(self._chunk(model, {}, finish))
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            log("  SSE tool_call complete")
        except Exception as e:
            log("  SSE tool call client gone: " + repr(e))

    def _slow_stream(self, model, prefix="slow token ", count=60, delay=0.8):
        try:
            self._sse_headers()
            for i in range(1, count + 1):
                self._sse(self._chunk(model, {"content": f"{prefix}{i} "}))
                time.sleep(delay)
            self._sse(self._chunk(model, {}, "stop"))
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            log("  slow stream complete")
        except Exception as e:
            log("  slow stream client disconnected: " + repr(e))

    def _stall_stream(self, model, before_tokens=False):
        try:
            self._sse_headers()
            if before_tokens:
                self.wfile.flush()
                time.sleep(20)
            else:
                for i in range(1, 4):
                    self._sse(self._chunk(model, {"content": f"stall token {i} "}))
                time.sleep(20)
            self._sse(self._chunk(model, {"content": "FINISHED-STALL-STREAM"}))
            self._sse(self._chunk(model, {}, "stop"))
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            log("  stall stream complete")
        except Exception as e:
            log("  stall stream client disconnected: " + repr(e))

    def _tail_pause_stream(self, model):
        try:
            self._sse_headers()
            self._sse(self._chunk(model, {"content": "All tokens have arrived. "}))
            self.wfile.flush()
            time.sleep(6)
            self._sse(self._chunk(model, {}, "stop"))
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            log("  tail pause stream complete")
        except Exception as e:
            log("  tail pause client disconnected: " + repr(e))

    def _abrupt_stream(self, model, graceful=False):
        try:
            self._sse_headers()
            self._sse(self._chunk(model, {"content": "FIRST-PART-ONE "}))
            self._sse(self._chunk(model, {"content": "FIRST-PART-TWO "}))
            if graceful:
                self.wfile.flush()
                self.close_connection = True
                return
            try:
                self.connection.shutdown(socket.SHUT_RDWR)
            except Exception:
                pass
            self.close_connection = True
            log("  abrupt stream close")
        except Exception as e:
            log("  abrupt stream client gone: " + repr(e))

    def _finish_no_done(self, model, with_finish=True):
        try:
            self._sse_headers()
            self._sse(self._chunk(model, {"content": "Answer with finish marker but "}))
            self._sse(self._chunk(model, {"content": "no DONE sentinel."}))
            self._sse(self._chunk(model, {}, "stop" if with_finish else None))
            self.wfile.flush()
            log("  SSE finished without [DONE]")
        except Exception as e:
            log("  SSE finish-no-done client gone: " + repr(e))


if __name__ == "__main__":
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(CERT, KEY)
    srv = ThreadingHTTPServer(("0.0.0.0", 8443), Handler)
    srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
    log("server listening on 0.0.0.0:8443")
    srv.serve_forever()
