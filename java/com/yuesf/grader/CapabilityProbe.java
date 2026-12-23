package com.yuesf.grader;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地 HTTP 通道探针：以 App 身份实测，结果如实写日志，不编数据。
 *
 * 2026-12-23 反编译实测结论（推翻早期「18791 = 包名+证书 ACL」的推断）：
 * - 18791 = com.stepos.stepclaw 的 StepOSProxyServer（默认端口 18791），
 *   只是 127.0.0.1 上的透传代理，上游是 https://biz-gw.stepos.com/model-proxy。
 *   它用 ROM 内置的 StepNet.CREDENTIALS_PROD 生成 zy-* 头与 HMAC-SHA256 zy-sign，
 *   与调用方 App 的包名/证书无关。403 {"code":10014,"msg":"该应用无权访问此接口"}
 *   是上游云端网关返回的，不是本地按包名做的 ACL。
 * - 18790 = com.stepos.stepclaw 的 InterceptHttpServer（/hooks/* 钩子服务）。
 * - 18800 = 独立本地服务，常见能力路径全 404。
 * - 8765 = com.stepos.ability 的 MCP 网关，Bearer 校验必走云端账号 key 验证。
 */
public class CapabilityProbe {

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

        @Override
        public String toString() {
            return name + " -> HTTP " + status
                    + (err.isEmpty() ? "" : " (" + err + ")")
                    + " " + body;
        }
    }

    public static List<Result> probeAll(Context ctx) {
        List<Result> out = new ArrayList<Result>();
        // 18791 代理：多模态路径 + OpenAI 兼容路径 + 不存在的路径（区分 403 应用权限与 404 路由）
        String[] proxyPaths = new String[]{
                "/multimodal/MultimodalAbility",
                "/multimodal/ChatAbility",
                "/ability/AbilityInfo",
                "/chat/completions",
                "/v1/chat/completions"
        };
        for (String p : proxyPaths) {
            out.add(post(18791, p, "{}", null));
        }
        // 18790 hooks 服务 / 18800 未知服务的基线
        out.add(post(18790, "/health", "{}", null));
        out.add(post(18800, "/health", "{}", null));
        return out;
    }

    static Result post(int port, String path, String body, java.util.Map<String, String> headers) {
        try {
            URL u = new URL("http://127.0.0.1:" + port + path);
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(6_000);
            c.setReadTimeout(20_000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            if (headers != null) {
                for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            byte[] data = body.getBytes("utf-8");
            c.setFixedLengthStreamingMode(data.length);
            OutputStream os = c.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String rep = read(in);
            c.disconnect();
            return new Result(port + path, code, rep, "");
        } catch (Exception e) {
            return new Result(port + path, 0, "", String.valueOf(e.getMessage()));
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
