#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PhoneAI remote MCP bridge.

把任务交给手机执行：本机 stdio MCP server，转发到手机上 daemon 的 HTTP 端点
（默认 127.0.0.1:19086，需要先 adb forward tcp:19086 tcp:19086）。

用法（配到任意 MCP 客户端）：
  {"mcpServers": {"phoneai": {"command": "python3",
    "args": ["/path/to/stepneo-phone-agent/bridge/phone-remote-mcp.py"]}}}

工具：
  phone_task    提交任务（text），wait=true 时等到完成并直接返回结果
  phone_status  看当前状态
  phone_result  读最近一次结果全文
"""
import json
import os
import sys
import subprocess
import time
import urllib.error
import urllib.request

BASE = os.environ.get("PHONEAI_BASE", "http://127.0.0.1:19086")
POLL = 3
MAX_WAIT = int(os.environ.get("PHONEAI_MAX_WAIT", "900"))

TOOLS = [
    {
        "name": "phone_task",
        "description": (
            "Hand a task to the Android phone and let PhoneAI execute it there. Write the task the same way "
            "you would describe it to a person: goal, starting point, numbered steps, success criteria, constraints. "
            "The phone runs it on a background virtual screen by default, so the owner keeps using the phone. "
            "With wait=true (default) this blocks until the task finishes and returns the phone's answer; "
            "set wait=false to just queue it and poll phone_status / phone_result."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "task description in Chinese or English"},
                "wait": {"type": "boolean", "description": "block until finished (default true)"},
            },
            "required": ["text"],
            "additionalProperties": False,
        },
    },
    {
        "name": "phone_status",
        "description": "Current PhoneAI task status on the phone (completed/failed/running + task id).",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "phone_result",
        "description": "Full text of the most recent task result on the phone, plus its status.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
]


def http(method, path, body=None, timeout=20):
    data = body.encode("utf-8") if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", "text/plain; charset=utf-8")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def call(name, args):
    try:
        if name == "phone_task":
            text = (args.get("text") or "").strip()
            if not text:
                return {"isError": True, "text": "text is required"}
            wait = args.get("wait", True)
            queued = http("POST", "/task", text)
            if not queued.get("ok"):
                return {"isError": True, "text": json.dumps(queued, ensure_ascii=False)}
            if not wait:
                return {"isError": False, "text": json.dumps(queued, ensure_ascii=False)}
            t0 = time.time()
            last = ""
            while time.time() - t0 < MAX_WAIT:
                time.sleep(POLL)
                st = http("GET", "/status").get("status", "")
                if st != last:
                    last = st
                if st.startswith(("completed", "failed", "cancelled")):
                    res = http("GET", "/result")
                    return {"isError": False,
                            "text": json.dumps({"status": st, "elapsed_sec": round(time.time() - t0, 1),
                                                "result": res.get("result", "")}, ensure_ascii=False)}
            return {"isError": True, "text": "timeout waiting for the phone task: " + last}
        if name == "phone_status":
            return {"isError": False, "text": json.dumps(http("GET", "/status"), ensure_ascii=False)}
        if name == "phone_result":
            r = http("GET", "/result")
            return {"isError": False, "text": json.dumps({"status": r.get("status", ""),
                                                          "result": r.get("result", "")}, ensure_ascii=False)}
        return {"isError": True, "text": "unknown tool: " + name}
    except urllib.error.URLError as e:
        return {"isError": True,
                "text": "cannot reach the phone at %s (%s). Run: adb forward tcp:19086 tcp:19086" % (BASE, e)}
    except Exception as e:  # noqa: BLE001
        return {"isError": True, "text": "%s: %s" % (type(e).__name__, e)}


def reply(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def ensure_forward():
    """启动时顺手建好端口转发（USB/无线 adb 都适用），失败不致命。"""
    serial = os.environ.get("PHONEAI_SERIAL", "")
    cmd = ["adb"] + (["-s", serial] if serial else []) + ["forward", "tcp:19086", "tcp:19086"]
    try:
        subprocess.run(cmd, timeout=8, capture_output=True)
    except Exception:
        pass


def main():
    ensure_forward()
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except Exception:
            continue
        mid = msg.get("id")
        method = msg.get("method", "")
        if method == "initialize":
            reply({"jsonrpc": "2.0", "id": mid, "result": {
                "protocolVersion": msg.get("params", {}).get("protocolVersion", "2025-11-25"),
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "phoneai-remote", "version": "0.1.0"},
                "instructions": "phone_task hands a task to the Android phone; the phone executes it on a "
                                "background screen and returns its answer.",
            }})
        elif method == "tools/list":
            reply({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            p = msg.get("params", {}) or {}
            r = call(p.get("name", ""), p.get("arguments") or {})
            reply({"jsonrpc": "2.0", "id": mid,
                   "result": {"content": [{"type": "text", "text": r["text"]}],
                              "isError": r.get("isError", False)}})
        elif mid is not None:
            reply({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}})


if __name__ == "__main__":
    main()
