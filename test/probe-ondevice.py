#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端侧多模态能力探针（只读探测，不改手机任何配置）

目的：把「手机端侧模型能不能被第三方 App 调用」从推测变成可复现的事实。
只做三件事：转发本地端口、发探测请求、打印结果。

当前已知的手机侧通道（Step AOS / STEPX Neo 实测）：
  8765  /mcp    标准 MCP over HTTP（JSON-RPC 2.0），需 Authorization: Bearer <api key>
                key 由云端 otter-gateway.stepaos.com/api/ide-ability/v1/verify 校验，
                绑定 package_name + md5 + 设备账号登录态
  18791 /<ability>  能力路由 HTTP。/multimodal/MultimodalAbility 等；
                鉴权按调用方 App 身份（包名 + 签名 + 云端 rules）判定，
                未授权调用返回 403 {"code":10014,"msg":"该应用无权访问此接口"}
  18790 /<path>   能力路由（另一组路径），未命中返回 {"error":"not found","path":...}
  18800           keep-alive 服务，未知路径 404

用法：
  ./test/probe-ondevice.py                      # 只探测端口与 18791 鉴权基线
  ./test/probe-ondevice.py --key <api key>      # 额外用 key 连 8765 MCP，拉工具清单
  STEPOS_MCP_KEY=xxx ./test/probe-ondevice.py   # 同上，key 从环境变量读
  ./test/probe-ondevice.py --key <k> --image 1.jpg --tool <工具名>   # 送图测延迟

依赖：Python 3 标准库 + adb。不需要 Android SDK，不改手机任何数据。
"""

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

PORTS = [8765, 18790, 18791, 18800]
DEFAULT_ADB = "/Users/yuesf/project/amoo/tools/platform-tools/adb"
MCP_PATH = "/mcp"
ABILITY_PATHS = [
    "/multimodal/MultimodalAbility",
    "/multimodal/ChatAbility",
    "/ability/AbilityInfo",
]


def log(msg):
    print(msg, flush=True)


def run_adb(adb, serial, args, timeout=30):
    cmd = [adb]
    if serial:
        cmd += ["-s", serial]
    cmd += args
    try:
        out = subprocess.run(cmd, capture_output=True, timeout=timeout)
        return out.returncode, out.stdout.decode("utf-8", "replace"), out.stderr.decode("utf-8", "replace")
    except subprocess.TimeoutExpired:
        return 124, "", "timeout"


def pick_device(adb):
    code, out, _ = run_adb(adb, None, ["devices"])
    if code != 0:
        return None
    sers = []
    for line in out.splitlines():
        line = line.strip()
        if "\tdevice" in line:
            sers.append(line.split("\t")[0])
    if not sers:
        return None
    # 优先无线调试设备
    tls = [s for s in sers if "adb-tls-connect" in s]
    return (tls or sers)[0]


def http_post(port, path, body, headers=None, timeout=60):
    """返回 (status, body_text, elapsed_ms)"""
    url = "http://127.0.0.1:%d%s" % (port, path)
    data = json.dumps(body).encode("utf-8") if not isinstance(body, bytes) else body
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, headers=hdrs, method="POST")
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, raw, int((time.time() - t0) * 1000), dict(resp.headers)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return e.code, raw, int((time.time() - t0) * 1000), dict(e.headers)
    except Exception as e:
        return 0, "ERR %s" % e, int((time.time() - t0) * 1000), {}


def parse_mcp_body(raw):
    """Streamable HTTP 可能返回 SSE，抽出 JSON"""
    raw = raw.strip()
    if not raw:
        return None
    if raw.startswith("{"):
        try:
            return json.loads(raw)
        except Exception:
            return None
    chunks = []
    for line in raw.splitlines():
        if line.startswith("data:"):
            chunks.append(line[5:].strip())
    for c in chunks:
        try:
            return json.loads(c)
        except Exception:
            continue
    return None


def probe_ports(adb, serial):
    log("== 1. 转发本地端口 ==")
    for p in PORTS:
        code, out, err = run_adb(adb, serial, ["forward", "tcp:%d" % p, "tcp:%d" % p])
        log("   forward %d -> %s" % (p, "ok" if code == 0 else "fail " + err.strip()[:80]))
    log("")


def probe_baseline():
    log("== 2. 18791 能力路由鉴权基线（未授权身份）==")
    for path in ABILITY_PATHS:
        st, body, ms, _ = http_post(18791, path, {"probe": True})
        log("   %-34s http=%s %4dms  %s" % (path, st, ms, body.strip()[:110]))
    log("")
    log("== 3. 8765 MCP 路由基线（无 key）==")
    st, body, ms, _ = http_post(8765, MCP_PATH, {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
    log("   %-34s http=%s %4dms  %s" % (MCP_PATH, st, ms, body.strip()[:160]))
    log("")


def mcp_session(adb, serial, key):
    """初始化 MCP 会话，返回 (session_id, tools)"""
    hdrs = {
        "Authorization": "Bearer %s" % key,
        "Accept": "application/json, text/event-stream",
    }
    init = {
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {
            "protocolVersion": "2025-06-18",
            "capabilities": {},
            "clientInfo": {"name": "grader-probe", "version": "0.1"},
        },
    }
    st, body, ms, resp_h = http_post(8765, MCP_PATH, init, hdrs)
    log("   initialize: http=%s %dms" % (st, ms))
    if st != 200:
        log("   响应: %s" % body.strip()[:300])
        return None, None
    sid = resp_h.get("Mcp-Session-Id") or resp_h.get("mcp-session-id")
    log("   session-id: %s" % sid)
    obj = parse_mcp_body(body)
    if obj and "result" in obj:
        info = obj["result"].get("serverInfo", {})
        log("   server: %s %s" % (info.get("name"), info.get("version")))
    if sid:
        hdrs["Mcp-Session-Id"] = sid
        # 通知 initialized（无 id）
        try:
            req = urllib.request.Request(
                "http://127.0.0.1:%d%s" % (8765, MCP_PATH),
                data=json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}).encode(),
                headers=hdrs, method="POST")
            urllib.request.urlopen(req, timeout=30).read()
        except Exception:
            pass
    st, body, ms, _ = http_post(8765, MCP_PATH, {"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, hdrs)
    log("   tools/list: http=%s %dms" % (st, ms))
    obj = parse_mcp_body(body)
    tools = []
    if obj and "result" in obj:
        tools = obj["result"].get("tools", [])
    return sid, tools


def dump_tools(tools):
    log("")
    log("== 4. 工具清单（%d 个）==" % len(tools))
    for t in tools:
        desc = (t.get("description") or "").strip().replace("\n", " ")
        props = (t.get("inputSchema") or {}).get("properties", {})
        req = (t.get("inputSchema") or {}).get("required", [])
        log("   - %s" % t.get("name"))
        if desc:
            log("       %s" % desc[:160])
        if props:
            log("       入参: %s%s" % (
                ", ".join(sorted(props.keys())),
                "（必填: %s）" % ", ".join(req) if req else ""))


def call_tool(sid, key, tool, args, timeout=180):
    hdrs = {
        "Authorization": "Bearer %s" % key,
        "Accept": "application/json, text/event-stream",
    }
    if sid:
        hdrs["Mcp-Session-Id"] = sid
    body = {"jsonrpc": "2.0", "id": 3, "method": "tools/call",
            "params": {"name": tool, "arguments": args}}
    st, raw, ms, _ = http_post(8765, MCP_PATH, body, hdrs, timeout)
    return st, raw, ms


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default=os.environ.get("ADB", DEFAULT_ADB))
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    ap.add_argument("--key", default=os.environ.get("STEPOS_MCP_KEY"))
    ap.add_argument("--image", help="要送测的图片路径")
    ap.add_argument("--tool", help="送测用的工具名（配合 --image）")
    ap.add_argument("--question", default="识别这张图片里的题目和手写答案，只输出结构化结果。")
    args = ap.parse_args()

    if not os.path.exists(args.adb):
        log("找不到 adb: %s（可用 --adb 指定）" % args.adb)
        return 2

    serial = args.serial or pick_device(args.adb)
    if not serial:
        log("没找到已连接设备（先开无线调试并 adb connect）")
        return 2
    log("设备: %s" % serial)
    log("")

    probe_ports(args.adb, serial)
    probe_baseline()

    if not args.key:
        log("== 未提供 key，MCP 工具清单与送图测试跳过 ==")
        log("   拿 key 方式：手机 AI 空间 → 连接外部 Agent（WorkBuddy / 阶跃桌面伙伴 / 飞书CLI / 企业微信CLI）")
        log("   → 扫码配对 → 签发授权密钥。密钥绑定「包名 + 证书 md5 + 设备账号登录态」")
        log("   注意：grader 的包名/证书必须与签发身份一致，否则云端 verify 拒绝")
        return 0

    log("== 带 key 连接 8765 MCP ==")
    sid, tools = mcp_session(args.adb, serial, args.key)
    if tools:
        dump_tools(tools)

    if args.image and args.tool:
        log("")
        log("== 5. 送图测延迟 ==")
        with open(args.image, "rb") as f:
            b64 = base64.b64encode(f.read()).decode()
        call_args = {
            "image": b64,
            "image_base64": b64,
            "question": args.question,
            "text": args.question,
        }
        st, raw, ms = call_tool(sid, args.key, args.tool, call_args)
        log("   tools/call %s -> http=%s %dms" % (args.tool, st, ms))
        log("   响应: %s" % raw.strip()[:1200])
    return 0


if __name__ == "__main__":
    sys.exit(main())
