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
 * 18791 能力路由探针：以 App 身份（不是 shell）调本地多模态能力。
 *
 * 背景：18791 /multimodal/MultimodalAbility 是设备上真正的端侧多模态推理入口，
 * 鉴权是「进程级、按调用 App 身份（包名 + 证书 + 云端 rules.json）」，
 * 跟 8765 的账号级 api key 是两套独立机制。
 * 之前用 adb forward + curl 得到 403，调用方是 shell（UID 2000），不能代表 App 身份。
 * 这里以 com.yuesf.grader 的真实 App 身份实测，结果如实写日志，不编数据。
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
        String[] paths = new String[]{
                "/multimodal/MultimodalAbility",
                "/multimodal/ChatAbility",
                "/ability/AbilityInfo"
        };
        for (String p : paths) {
            out.add(post(18791, p, "{}", null));
        }
        // 握手后再试一次：看看 runtime_id / 自选 key 绑定会不会影响 18791
        String rid = Handshake.runtimeId;
        if (rid != null && !rid.isEmpty()) {
            String body = "{\"runtime_id\":\"" + rid + "\"}";
            out.add(post(18791, "/multimodal/MultimodalAbility", body, null));
        }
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
