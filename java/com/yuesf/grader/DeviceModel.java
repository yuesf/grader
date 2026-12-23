package com.yuesf.grader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

/**
 * 端侧模型通道：手机本地 MCP 服务（阶跃 STEPX 的设备 MCP 服务，127.0.0.1:8765/mcp）。
 *
 * 通道形态（已实测，见 docs/端侧多模态接入-分析与开发交接.md）：
 *   - JSON-RPC 2.0 over HTTP，路径 /mcp；
 *   - 鉴权是 Authorization: Bearer &lt;key&gt;，key 由云端按「包名 + 证书 md5 + 设备账号」校验；
 *   - 工具集里有 image（使用图片分析），背后是端侧 Qwen3-VL（vision-chat-qnn-vlm）。
 *
 * 这个类只负责「识别」这一个环节：把试卷图片交给端侧模型，拿回与 Model.recognize 同样结构的
 * 题目数组。求解、判分、解析仍然走云端 —— 端侧小模型跑不出可靠的解答题推理。
 *
 * 铁律：端侧失败就如实报错，不产出替代结果，也不静默回落到别处假装成功。
 */
public class DeviceModel {

    public static final String HOST = "127.0.0.1";
    public static final int PORT = 8765;
    public static final String PATH = "/mcp";
    public static final String TOOL_IMAGE = "image";

    /** 端侧识别：单次最多 90 秒。端侧本该是秒级，给足余量。 */
    static final int TIMEOUT = 90_000;

    /* ---------- 探测状态 ---------- */

    /** 设备 MCP 服务连不上。 */
    public static final int NO_SERVICE = 0;
    /** 服务在，但没填 Bearer 密钥。 */
    public static final int NO_KEY = 1;
    /** 密钥无效或未授权（401/403），云端 ACL 拒绝。 */
    public static final int DENIED = 2;
    /** 通道正常，initialize 通了。 */
    public static final int READY = 3;

    /** 探测时的细节，界面上要如实显示，不能只给一个「不可用」。 */
    public static String lastDetail = "";

    /**
     * 凭证提供者：握手换来的运行凭证。
     * 用接口隔离，是为了让 JVM 单测不必编译依赖 android.os.Binder 的 Handshake 类。
     */
    public interface CredentialProvider {
        /** 握手换凭证；成功返回运行凭证 id，失败返回空串。 */
        String runtimeId();
        /** 最近一次失败原因，如实展示。 */
        String detail();
    }

    /** 当前的凭证提供者，由 Handshake 在 App 启动时注入。 */
    static CredentialProvider credentialProvider = null;

    /**
     * 探测端侧通道是否可用。
     * 返回 READY / NO_KEY / DENIED / NO_SERVICE，细节看 lastDetail。
     */
    public static int probe(Store db) {
        lastDetail = "";
        lastStoreKey = db.deviceMcpKey();
        try {
            // 第一步：握手换运行凭证（不需要预置密钥，靠 App 身份换）
            CredentialProvider cp = credentialProvider;
            if (cp != null && cp.runtimeId() != null && !cp.runtimeId().isEmpty()) {
                // 第二步：带着运行凭证打 initialize，200 说明通道真的通了
                HttpURLConnection c = open("");
                Resp r = post(c, initBody(), authHeaders());
                if (r.status == 200) {
                    lastDetail = "已连接（握手凭证 " + cut(cp.runtimeId(), 12) + "… 生效）";
                    return READY;
                }
                // 握手成功 = 身份被设备认可；但 8765 认的是「账号级 api key」，
                // 那是阶跃云端登录态的凭据，不是握手能换到的 runtime_id。
                lastDetail = "握手成功（身份已认可），但 8765 仍要「账号级 api key」"
                        + "（HTTP " + r.status + "）。runtime_id 只是运行时身份标识，不是 Bearer。";
                return DENIED;
            }
            // 握手没成，退回「手填 Bearer」的老路
            String key = db.deviceMcpKey();
            if (key != null && !key.trim().isEmpty()) {
                HttpURLConnection c = open("");
                Resp r = post(c, initBody(), bearer(key));
                if (r.status == 200) {
                    lastDetail = "已连接（用手填的 Bearer）";
                    return READY;
                }
                lastDetail = "Bearer 被拒（HTTP " + r.status + "）：" + cut(r.body, 160);
                return DENIED;
            }
            lastDetail = "握手没通过，也没有可用的 Bearer。"
                    + (cp == null ? "（未接入握手）" : cp.detail());
            return NO_KEY;
        } catch (Exception e) {
            lastDetail = "连不上设备 MCP 服务（" + HOST + ":" + PORT + "）：" + msg(e);
            return NO_SERVICE;
        }
    }

    /** 给界面用的一句话状态。 */
    public static String statusText(Store db) {
        int st = probe(db);
        switch (st) {
            case READY:
                return "端侧模型：可用 —— " + lastDetail;
            case NO_KEY:
                return "端侧模型：未配置 —— " + lastDetail;
            case DENIED:
                return "端侧模型：密钥被拒 —— " + lastDetail;
            default:
                return "端侧模型：不可用 —— " + lastDetail;
        }
    }

    /* ---------- 识别 ---------- */

    /**
     * 用端侧模型识别整页试卷。
     * 返回结构与 Model.recognizeBanded 一致：questions[{no,group,stem,student_answer,type,box,answer_box}]，
     * 坐标是整页归一化的 0~1。
     *
     * 端侧模型只吃整页图（它自己做不了切条），一次一张图，不并发。
     */
    public static JSONArray recognize(Store db, File img) throws Exception {
        // 凭证：优先用握手换来的运行凭证，没有再用手填的 Bearer
        CredentialProvider cp = credentialProvider;
        if ((cp == null || cp.runtimeId() == null || cp.runtimeId().isEmpty())
                && (db.deviceMcpKey() == null || db.deviceMcpKey().trim().isEmpty()))
            throw new Exception("端侧识别没开：握手没通过，也没有可用的 Bearer 密钥。"
                    + (cp == null ? "（未接入握手）" : cp.detail()));

        Bitmap bm = BitmapFactory.decodeFile(img.getAbsolutePath());
        if (bm == null) throw new Exception("图片解码失败");
        byte[] raw = jpeg(bm, 80);
        bm.recycle();

        HttpURLConnection c = open("");
        Resp init = post(c, initBody(), authHeaders());
        if (init.status != 200) {
            throw new Exception("端侧服务拒绝连接（HTTP " + init.status + "）："
                    + (init.body == null || init.body.isEmpty() ? "无响应体" : cut(init.body, 200)));
        }
        Map<String, String> h = authHeaders();
        String sid = init.sessionId;
        if (sid != null && !sid.isEmpty()) h.put("Mcp-Session-Id", sid);

        // 通知服务端会话已就绪（失败不致命）
        try {
            post(open(""), "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", h);
        } catch (Exception ignored) { }

        String b64 = Base64.encodeToString(raw, Base64.NO_WRAP);
        JSONObject args = new JSONObject();
        args.put("image", b64);
        args.put("image_base64", b64);
        args.put("question", RECOGNIZE_QUESTION);
        args.put("text", RECOGNIZE_QUESTION);
        args.put("prompt", RECOGNIZE_QUESTION);

        JSONObject call = new JSONObject();
        call.put("jsonrpc", "2.0");
        call.put("id", 3);
        call.put("method", "tools/call");
        JSONObject params = new JSONObject();
        params.put("name", TOOL_IMAGE);
        params.put("arguments", args);
        call.put("params", params);

        Resp r = post(open(""), call.toString(), h);
        if (r.status != 200) {
            throw new Exception("端侧识别失败（HTTP " + r.status + "）："
                    + (r.body == null || r.body.isEmpty() ? "无响应体" : cut(r.body, 200)));
        }
        JSONObject obj = parseJsonLoose(r.body);
        if (obj == null) throw new Exception("端侧返回的不是 JSON，无法解析");
        if (obj.has("error")) {
            JSONObject e = obj.optJSONObject("error");
            throw new Exception("端侧报错：" + (e == null ? obj.optString("error") : e.optString("message", "")));
        }
        JSONObject res = obj.optJSONObject("result");
        if (res == null) throw new Exception("端侧没有返回 result");
        if (res.optBoolean("isError", false)) throw new Exception("端侧工具执行失败：" + cut(textOf(res), 200));

        String text = textOf(res);
        JSONArray qs = extractQuestions(text);
        if (qs == null || qs.length() == 0)
            throw new Exception("端侧模型没有识别出任何题目（返回内容前 200 字：" + cut(text, 200) + "）");
        return qs;
    }

    /** 端侧识别要用的提问：与云端 RECOGNIZE 提示词同口径，保证两边输出结构一致。 */
    static final String RECOGNIZE_QUESTION =
            "识别这张试卷上的每一道小题。对每道题输出：题号 no、题干 stem、学生作答 student_answer、"
            + "题型 type（计算/填空/选择/解答/未知）、位置 box 和 作答位置 answer_box（都是整页归一化坐标 0~1 的 x,y,w,h）。"
            + "只输出 JSON，形如 {\"questions\":[{\"no\":1,\"stem\":\"…\",\"student_answer\":\"…\","
            + "\"type\":\"计算\",\"box\":{\"x\":0.1,\"y\":0.2,\"w\":0.3,\"h\":0.05},"
            + "\"answer_box\":{\"x\":0.2,\"y\":0.21,\"w\":0.05,\"h\":0.02}}]}。"
            + "一道题都不能漏，没拍到的不要编。";

    /** 从 tools/call 的结果里挖出文本内容。 */
    static String textOf(JSONObject result) {
        try {
            JSONObject sc = result.optJSONObject("structuredContent");
            if (sc != null) return sc.toString();
            JSONArray content = result.optJSONArray("content");
            if (content != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    JSONObject c = content.optJSONObject(i);
                    if (c == null) continue;
                    String t = c.optString("text", "");
                    if (t.isEmpty() && c.optJSONObject("json") != null) t = c.optJSONObject("json").toString();
                    if (!t.isEmpty()) sb.append(t);
                }
                if (sb.length() > 0) return sb.toString();
            }
            return result.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 从模型文本里抠出题目数组。
     * 模型可能包在 ```json 代码块里，也可能前后带废话，所以先定位最外层的花括号再解析。
     */
    static JSONArray extractQuestions(String text) {
        if (text == null) return null;
        String t = text.trim();
        int s = t.indexOf('{');
        int e = t.lastIndexOf('}');
        if (s >= 0 && e > s) {
            try {
                JSONObject o = new JSONObject(t.substring(s, e + 1));
                JSONArray a = o.optJSONArray("questions");
                if (a != null) return a;
                JSONArray a2 = o.optJSONArray("q");
                if (a2 != null) return a2;
                JSONArray a3 = o.optJSONArray("results");
                if (a3 != null) return a3;
            } catch (Exception ignored) { }
        }
        // 退一步：整段就是数组
        int b = t.indexOf('[');
        int c = t.lastIndexOf(']');
        if (b >= 0 && c > b) {
            try {
                JSONArray a = new JSONArray(t.substring(b, c + 1));
                if (a.length() > 0) return a;
            } catch (Exception ignored) { }
        }
        return null;
    }

    /* ---------- HTTP ---------- */

    /** 设备 MCP 服务在手机上，App 走回环地址直连即可（不需要 adb 端口转发）。 */
    static HttpURLConnection open(String path) throws Exception {
        URL u = new URL("http://" + HOST + ":" + PORT + PATH + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8_000);
        c.setReadTimeout(TIMEOUT);
        c.setDoOutput(true);
        c.setUseCaches(false);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        return c;
    }

    static Map<String, String> bearer(String key) {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Authorization", "Bearer " + key);
        return h;
    }

    /**
     * 鉴权头：优先用握手换来的运行凭证（runtime_id），没有就用手填的 Bearer。
     * 阶跃 MCP 的完整头清单（反编译自 ability 1.5.1）：
     *   Authorization / zy-nonce / zy-sign / zy-timestamp / zy-trace-id /
     *   zy-app-id / zy-app-ver-code / zy-app-ver-name / zy-client-type /
     *   zy-client-lang / zy-device-id / zy-device-model / zy-device-brand / zy-system-ver
     * 其中 zy-sign 是 HMAC-SHA256 签名、zy-nonce 来自握手 —— 这部分需要 App 侧持有
     * 阶跃下发的签名密钥才能算，目前先按最小可用集（Authorization + 运行凭证）试。
     */
    static Map<String, String> authHeaders() {
        Map<String, String> h = new HashMap<String, String>();
        CredentialProvider cp = credentialProvider;
        String rid = cp == null ? "" : cp.runtimeId();
        if (rid != null && !rid.isEmpty()) {
            // 握手凭证：runtime_id 既是运行时身份，也可能就是 Bearer 本身
            h.put("Authorization", "Bearer " + rid);
            h.put("zy-app-id", rid);
            h.put("X-Runtime-Id", rid);
            h.put("zy-client-type", "android");
            h.put("zy-timestamp", String.valueOf(System.currentTimeMillis()));
        } else {
            String key = lastStoreKey;
            if (key != null && !key.isEmpty()) h.put("Authorization", "Bearer " + key);
        }
        return h;
    }

    /** probe/recognize 时暂存一下 Store 的 key，供 authHeaders 兜底。 */
    static String lastStoreKey = "";

    static String initBody() {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", "2.0");
            o.put("id", 1);
            o.put("method", "initialize");
            JSONObject p = new JSONObject();
            p.put("protocolVersion", "2025-06-18");
            p.put("capabilities", new JSONObject());
            JSONObject ci = new JSONObject();
            ci.put("name", "grader");
            ci.put("version", "0.8");
            p.put("clientInfo", ci);
            o.put("params", p);
        } catch (Exception ignored) { }
        return o.toString();
    }

    static class Resp {
        int status;
        String body = "";
        String sessionId = "";
    }

    static Resp post(HttpURLConnection c, String body, Map<String, String> headers) throws Exception {
        Resp r = new Resp();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet())
                if (e.getValue() != null) c.setRequestProperty(e.getKey(), e.getValue());
        }
        byte[] data = body.getBytes("utf-8");
        c.setFixedLengthStreamingMode(data.length);
        OutputStream os = c.getOutputStream();
        try {
            os.write(data);
            os.flush();
        } finally {
            os.close();
        }
        r.status = c.getResponseCode();
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        r.body = readAll(in);
        String sid = c.getHeaderField("Mcp-Session-Id");
        if (sid == null) sid = c.getHeaderField("mcp-session-id");
        r.sessionId = sid == null ? "" : sid;
        c.disconnect();
        return r;
    }

    static String readAll(InputStream in) {
        if (in == null) return "";
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "utf-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 宽松解析：Streamable HTTP 可能返回 SSE（data: {...}），先剥出 JSON 那一行。
     */
    static JSONObject parseJsonLoose(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        if (t.startsWith("{")) {
            try { return new JSONObject(t); } catch (Exception ignored) { }
        }
        String[] lines = t.split("\n");
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith("data:")) s = s.substring(5).trim();
            if (!s.startsWith("{")) continue;
            try { return new JSONObject(s); } catch (Exception ignored) { }
        }
        return null;
    }

    static byte[] jpeg(Bitmap bm, int quality) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bm.compress(Bitmap.CompressFormat.JPEG, quality, bos);
        return bos.toByteArray();
    }

    static String cut(String s, int n) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    static String msg(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m;
    }
}
