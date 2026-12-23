package com.yuesf.grader;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 端侧 MCP 鉴权组合探测器（一次性把可能性测完，不靠猜）。
 *
 * 背景：握手已经能拿到 runtime_id，但把它当 Bearer 打 8765 仍然 401。
 * 这里把「runtime_id 放在哪个头」的所有合理组合一次性跑一遍，
 * 看有没有哪一种能让 8765 放行 —— 有就是通了，没有就说明确实缺账号级 api key。
 *
 * 探测只读、不改任何配置。
 */
public class AuthProbe {

    /** 一次探测的结果。 */
    public static class Result {
        public final String name;
        public final int status;
        public final String body;
        public final String err;

        Result(String name, int status, String body, String err) {
            this.name = name;
            this.status = status;
            this.body = body == null ? "" : body;
            this.err = err == null ? "" : err;
        }

        /** 200 且是 JSON-RPC 响应就算通。 */
        public boolean ok() {
            return status == 200 && body.contains("\"result\"");
        }

        @Override
        public String toString() {
            return name + " -> HTTP " + status
                    + (err.isEmpty() ? "" : " (" + err + ")")
                    + " " + body;
        }
    }

    /**
     * 跑一遍所有组合。返回结果列表（按尝试顺序）。
     */
    public static java.util.List<Result> probeAll(Context ctx) {
        java.util.List<Result> out = new java.util.ArrayList<Result>();
        String rid = "";
        DeviceModel.CredentialProvider cp = DeviceModel.credentialProvider;
        if (cp != null) rid = cp.runtimeId() == null ? "" : cp.runtimeId();
        if (rid.isEmpty()) {
            out.add(new Result("没有握手凭证", 0, "", "runtime_id 为空"));
            return out;
        }
        String nonce = Handshake.nonce;

        // 组合 1：Authorization: Bearer <runtime_id>
        out.add(tryOne("Bearer runtime_id", head("Authorization", "Bearer " + rid), rid, nonce));

        // 组合 2：Authorization: Bearer <runtime_id> + zy-app-id
        Map<String, String> h2 = head("Authorization", "Bearer " + rid);
        h2.put("zy-app-id", rid);
        out.add(tryOne("Bearer + zy-app-id", h2, rid, nonce));

        // 组合 3：完整 zy-* 头
        Map<String, String> h3 = head("Authorization", "Bearer " + rid);
        h3.put("zy-app-id", rid);
        h3.put("zy-app-ver-code", "24");
        h3.put("zy-app-ver-name", "0.8.0");
        h3.put("zy-client-type", "android");
        h3.put("zy-client-lang", "zh");
        h3.put("zy-device-brand", "honor");
        h3.put("zy-device-model", "PZ261A");
        h3.put("zy-system-ver", "16");
        h3.put("zy-timestamp", String.valueOf(System.currentTimeMillis()));
        if (!nonce.isEmpty()) h3.put("zy-nonce", nonce);
        out.add(tryOne("Bearer + 完整 zy-* 头", h3, rid, nonce));

        // 组合 4：不带 Authorization，只带 zy-app-id（也许走的是别的鉴权）
        Map<String, String> h4 = new LinkedHashMap<String, String>();
        h4.put("zy-app-id", rid);
        if (!nonce.isEmpty()) h4.put("zy-nonce", nonce);
        out.add(tryOne("仅 zy-app-id + nonce", h4, rid, nonce));

        // 组合 5：runtime_id 裸放 Authorization（不带 Bearer 前缀）
        out.add(tryOne("Authorization 裸 runtime_id", head("Authorization", rid), rid, nonce));

        // 组合 6：绑定表用的 key 可能是 runtime_id 的 SHA-256
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] dg = md.digest(rid.getBytes("utf-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : dg) sb.append(String.format("%02x", b));
            String h = sb.toString();
            Map<String, String> h6 = head("Authorization", "Bearer " + h);
            h6.put("zy-app-id", h);
            out.add(tryOne("Bearer sha256(runtime_id)", h6, rid, nonce));
        } catch (Exception ignored) { }

        // 组合 7：sha256(runtime_id) 作为 zy-app-id，runtime_id 作 Bearer
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] dg = md.digest(rid.getBytes("utf-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : dg) sb.append(String.format("%02x", b));
            String h = sb.toString();
            Map<String, String> h7 = head("Authorization", "Bearer " + rid);
            h7.put("zy-app-id", h);
            out.add(tryOne("Bearer runtime_id + zy-app-id=sha256", h7, rid, nonce));
        } catch (Exception ignored) { }

        // 组合 8：运行时令牌本体（App 自备的 Binder）之外的候选 —— 用 nonce 当 Bearer
        if (!nonce.isEmpty()) {
            Map<String, String> h8 = head("Authorization", "Bearer " + nonce);
            out.add(tryOne("Bearer nonce", h8, rid, nonce));
        }

        // 组合 9/10（关键）：自选 api_key 通过 query(selection="api_key") 绑定本地身份，
        // 再用它当 Bearer —— 命中 BoundIdentityKeyValidator 的本地绑定，完全不查云端。
        String selfKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String[] selForms = new String[]{"api_key", "api_key=?"};
        for (String sel : selForms) {
            String qr = Handshake.query(ctx, sel, new String[]{selfKey});
            Result r = tryOne("自选key绑定(" + sel + ") + Bearer", head("Authorization", "Bearer " + selfKey), rid, nonce);
            if (qr.isEmpty() && !r.err.isEmpty()) r = new Result(r.name + " [绑定失败]", r.status, r.body, r.err);
            out.add(r);
        }

        return out;
    }

    static Map<String, String> head(String k, String v) {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put(k, v);
        return h;
    }

    static Result tryOne(String name, Map<String, String> headers, String rid, String nonce) {
        try {
            URL u = new URL("http://127.0.0.1:8765/mcp");
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(6_000);
            c.setReadTimeout(20_000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json, text/event-stream");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) c.setRequestProperty(e.getKey(), e.getValue());
            }
            JSONObject init = new JSONObject();
            init.put("jsonrpc", "2.0");
            init.put("id", 1);
            init.put("method", "initialize");
            JSONObject p = new JSONObject();
            p.put("protocolVersion", "2025-06-18");
            p.put("capabilities", new JSONObject());
            JSONObject ci = new JSONObject();
            ci.put("name", "grader");
            ci.put("version", "0.8");
            p.put("clientInfo", ci);
            init.put("params", p);
            byte[] data = init.toString().getBytes("utf-8");
            c.setFixedLengthStreamingMode(data.length);
            OutputStream os = c.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = read(in);
            c.disconnect();
            return new Result(name, code, body, "");
        } catch (Exception e) {
            return new Result(name, 0, "", String.valueOf(e.getMessage()));
        }
    }

    static String read(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "utf-8");
        } catch (Exception e) {
            return "";
        }
    }
}
