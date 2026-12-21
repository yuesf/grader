package com.yuesf.grader;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/** 全部模型调用：识别、独立求解、判分、解析生成、步骤复算。 */
public class Model {

    /** 一次批改（或一次解析）累计的 token 用量，用于给用户看真实消耗。 */
    static long tokIn = 0, tokOut = 0;

    public static void resetUsage() { tokIn = 0; tokOut = 0; }
    public static long usageIn() { return tokIn; }
    public static long usageOut() { return tokOut; }

    /* ---------------- 提示词 ---------------- */

    static final String RECOGNIZE = "你是数学试卷识别器。只做识别，不做判分。"
            + "只输出 JSON，不要解释、不要代码块。只依据图片内容，看不清的字段返回 null，禁止猜测、禁止增补题目。"
            + "输出结构：{\"questions\":[{\"no\":1,\"stem\":\"题干原文\",\"student_answer\":\"学生写的答案原文\","
            + "\"type\":\"选择|判断|填空|计算|解答\",\"box\":{\"x\":0.08,\"y\":0.12,\"w\":0.8,\"h\":0.06}}]}"
            + "box 为归一化坐标（0~1），相对整页图片，必须覆盖该题题干与作答区域。";

    static final String SOLVE = "你是数学解题器。独立求解下列题目，不要参考任何学生答案（这里也不会给你）。"
            + "只输出 JSON：{\"answers\":[{\"no\":1,\"answer\":\"最终答案\",\"thinking\":\"不超过30字的解法要点\"}]}"
            + "answer 必须是一个可直接比对的最终结果，例如 x=4、-8、64元、3<x<13。";

    static final String JUDGE = "你是判分器。给你一道题的题干、标准答案（由独立求解得到）、学生的作答。"
            + "只输出 JSON：{\"verdict\":\"right|wrong|unsure\",\"error_type\":\"概念不清|计算失误|审题偏差|步骤缺失|书写表达不规范 或空\","
            + "\"confidence\":0.0,\"reason\":\"一句话依据\"}"
            + "规则：等价形式（0.5 与 1/2、带不带单位）判 right；形式不同但数学上等价判 right；"
            + "无法确定时必须是 unsure，禁止硬判。";

    static final String JUDGE_BATCH = "你是判分器。给你一批题目，每题含题干、标准答案（独立求解得到）、学生作答。"
            + "只输出 JSON：{\"results\":[{\"no\":1,\"verdict\":\"right|wrong|unsure\","
            + "\"error_type\":\"概念不清|计算失误|审题偏差|步骤缺失|书写表达不规范 或空\","
            + "\"confidence\":0.0,\"reason\":\"一句话依据\"}]}"
            + "规则：等价形式（0.5 与 1/2、带不带单位）判 right；形式不同但数学上等价判 right；"
            + "无法确定必须是 unsure，禁止硬判。每一题都要返回一条，no 必须与输入一致。";

    static final String EXPLAIN = "你是讲解器。给你一道数学题、正确答案。请还原它的解题过程。"
            + "只输出 JSON：{\"steps\":[{\"desc\":\"这一步做什么\",\"expr\":\"这一步的算式\",\"result\":\"这一步得出的结果\"}]}"
            + "要求：每一步都要有算式，能顺着推到最后答案；不要跳步，不要只给结论；步骤 3~7 步。";

    /* ---------------- 对外方法 ---------------- */

    public static JSONArray recognize(Store db, File img) throws Exception {
        byte[] raw = readAll(img);
        String b64 = Base64.encodeToString(raw, Base64.NO_WRAP);

        JSONArray content = new JSONArray();
        JSONObject t = new JSONObject();
        t.put("type", "text");
        t.put("text", "识别这张试卷上的每一道题，给出题干、学生作答、题型和位置。");
        content.put(t);
        JSONObject im = new JSONObject();
        im.put("type", "image_url");
        JSONObject u = new JSONObject();
        u.put("detail", "high");
        u.put("url", "data:image/jpeg;base64," + b64);
        im.put("image_url", u);
        content.put(im);

        String out = chatX(db, db.modelVision(), RECOGNIZE, content, null, 6000, "low");
        JSONObject j = new JSONObject(stripFence(out));
        JSONArray arr = j.optJSONArray("questions");
        return arr == null ? new JSONArray() : arr;
    }

    public static JSONArray solve(Store db, JSONArray questions) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.optJSONObject(i);
            if (q == null) continue;
            sb.append("第").append(q.optInt("no")).append("题：").append(q.optString("stem")).append("\n");
        }
        sb.append("请逐题给出最终答案。");
        String out = chatX(db, db.modelText(), SOLVE, null, sb.toString(), 4000, "medium");
        JSONObject j = new JSONObject(stripFence(out));
        JSONArray a = j.optJSONArray("answers");
        return a == null ? new JSONArray() : a;
    }

    public static JSONObject judge(Store db, JSONObject q, String refAnswer) throws Exception {
        String user = "题干：" + q.optString("stem")
                + "\n标准答案（独立求解）：" + refAnswer
                + "\n学生作答：" + q.optString("student_answer");
        String out = chat(db, db.modelText(), JUDGE, null, user);
        return new JSONObject(stripFence(out));
    }

    /** 一批答案不一致的题，一次请求全部裁决，避免一题一次调用。 */
    public static JSONObject judgeBatch(Store db, JSONArray items) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            sb.append("第").append(it.optInt("no")).append("题\n题干：").append(it.optString("stem"))
                    .append("\n标准答案：").append(it.optString("ref"))
                    .append("\n学生作答：").append(it.optString("student")).append("\n\n");
        }
        String out = chatX(db, db.modelText(), JUDGE_BATCH, null, sb.toString(), 6000, "low");
        JSONObject j = new JSONObject(stripFence(out));
        JSONObject map = new JSONObject();
        JSONArray arr = j.optJSONArray("results");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.optJSONObject(i);
                if (r != null) map.put(String.valueOf(r.optInt("no")), r);
            }
        }
        return map;
    }

    public static JSONArray explain(Store db, JSONObject q, String answer) throws Exception {
        String user = "题目：" + q.optString("stem") + "\n正确答案：" + answer
                + "\n请还原解题过程。";
        String out = chatX(db, db.modelText(), EXPLAIN, null, user, 3000, "medium");
        JSONObject j = new JSONObject(stripFence(out));
        JSONArray a = j.optJSONArray("steps");
        return a == null ? new JSONArray() : a;
    }

    static String cut(String s) {
        if (s == null) return "";
        String t = s.replace("\n", " ").replace("\r", " ").trim();
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }

    /** 真打批改用的 POST /chat/completions，逐个域名试，返回可用性报告。 */
    public static String probeChat(String base, String key, String model) {
        StringBuilder sb = new StringBuilder();
        for (String b : altBases(base)) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(b);
            String str;
            try {
                JSONArray msgs = new JSONArray();
                JSONObject u = new JSONObject();
                u.put("role", "user");
                u.put("content", "只回复两个字：收到");
                msgs.put(u);
                JSONObject body = new JSONObject();
                body.put("model", model);
                body.put("messages", msgs);
                if (b.toLowerCase().contains("minimax")) {
                    body.put("reasoning_effort", "low");
                    body.put("max_completion_tokens", 32);
                } else {
                    body.put("max_tokens", 8);
                }
                String resp = httpJson(key, b + "/chat/completions", body.toString());
                JSONObject j = new JSONObject(resp);
                JSONArray ch = j.optJSONArray("choices");
                JSONObject c0 = ch == null ? null : ch.optJSONObject(0);
                JSONObject msg = c0 == null ? null : c0.optJSONObject("message");
                String content = msg == null ? "" : msg.optString("content", "").trim();
                if (content.isEmpty()) {
                    String fin = c0 == null ? "" : c0.optString("finish_reason", "");
                    throw new Exception("返回里没有 content（finish_reason=" + fin + "）原始返回：" + cut(resp));
                }
                str = "可用 ✓ 模型 " + model + " 回复：" + cut(content);
            } catch (Exception e) {
                String m = e.getMessage() == null ? "失败" : e.getMessage();
                if (m.contains("Unable to resolve host")) m = "域名解析失败（手机查不到这个域名）";
                str = "不可用：" + cut(m);
            }
            sb.append("\n   POST /chat/completions → ").append(str);
        }
        return sb.toString();
    }

    /** 逐个试可用域名，返回给人看的探测结果。 */
    public static String probe(String base, String key) {
        StringBuilder sb = new StringBuilder();
        for (String b : altBases(base)) {
            String r;
            try {
                java.util.List<String> ids = listModels(b, key);
                r = ids.isEmpty() ? "/models 返回空列表（域名通，但没给模型）" : "正常，共 " + ids.size() + " 个模型";
            } catch (Exception e) {
                r = e.getMessage() == null ? "失败" : e.getMessage().split("\n")[0];
                if (r.contains("Unable to resolve host")) r = "域名解析失败（这台手机查不到这个域名）";
                else if (r.startsWith("HTTP 401") || r.startsWith("HTTP 403"))
                    r = "域名通，但 Key 没通过鉴权：" + r;
                else if (r.startsWith("HTTP ")) r = "域名通，服务端返回：" + r;
            }
            if (sb.length() > 0) sb.append("\n");
            sb.append(b).append("\n   → ").append(r);
        }
        return sb.toString();
    }

    /** 拉取服务商的模型列表：GET {base}/models */
    public static java.util.List<String> listModels(String base, String key) throws Exception {
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        HttpURLConnection c = (HttpURLConnection) new URL(b + "/models").openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Authorization", "Bearer " + key);
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            BufferedReader br = new BufferedReader(new InputStreamReader(is, "utf-8"));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
        }
        if (code >= 400) throw new Exception("HTTP " + code);

        java.util.List<String> out = new java.util.ArrayList<>();
        JSONObject j = new JSONObject(sb.toString());
        JSONArray arr = j.optJSONArray("data");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", o.optString("name", ""));
                if (!id.isEmpty()) out.add(id);
            }
        } else {
            JSONArray arr2 = j.optJSONArray("models");
            if (arr2 != null) {
                for (int i = 0; i < arr2.length(); i++) {
                    JSONObject o = arr2.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id", o.optString("name", ""));
                    if (!id.isEmpty()) out.add(id);
                }
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    /* ---------------- 步骤数值复算 ---------------- */

    /** 返回 true=算对，false=算错，null=含字母等无法自动校验。 */
    public static Boolean verify(String expr, String result) {
        try {
            if (expr == null || expr.trim().isEmpty()) return null;
            Double a = eval(stripEquation(expr, result));
            Double b = eval(result);
            if (a == null || b == null) return null;
            return Math.abs(a - b) < 1e-6;
        } catch (Exception e) {
            return null;
        }
    }

    /** 从 "2+3=5" 里取等号左侧；没有等号则整串。 */
    static String stripEquation(String expr, String result) {
        int i = expr.lastIndexOf('=');
        if (i > 0 && i < expr.length() - 1) return expr.substring(0, i);
        return expr;
    }

    /** 极简四则运算求值，支持 + - * / × ÷ ( ) 与数字、小数点。 */
    static Double eval(String s) {
        if (s == null) return null;
        String t = s.replace("×", "*").replace("÷", "/").replace("－", "-").replace("＋", "+")
                .replace(" ", "").replace("=", "");
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = Character.isDigit(c) || c == '.' || c == '+' || c == '-' || c == '*' || c == '/'
                    || c == '(' || c == ')' || c == '%';
            if (!ok) return null;
        }
        if (t.isEmpty()) return null;
        try {
            return new Expr(t).parse();
        } catch (Exception e) {
            return null;
        }
    }

    static class Expr {
        final String s;
        int p = 0;

        Expr(String s) { this.s = s; }

        double parse() {
            double v = expr();
            return v;
        }

        double expr() {
            double v = term();
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == '+') { p++; v += term(); }
                else if (c == '-') { p++; v -= term(); }
                else break;
            }
            return v;
        }

        double term() {
            double v = factor();
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == '*') { p++; v *= factor(); }
                else if (c == '/') { p++; v /= factor(); }
                else break;
            }
            return v;
        }

        double factor() {
            if (p < s.length() && s.charAt(p) == '-') { p++; return -factor(); }
            if (p < s.length() && s.charAt(p) == '+') { p++; return factor(); }
            if (p < s.length() && s.charAt(p) == '(') {
                p++;
                double v = expr();
                if (p < s.length() && s.charAt(p) == ')') p++;
                return v;
            }
            int start = p;
            while (p < s.length() && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '.')) p++;
            if (start == p) throw new RuntimeException("bad");
            return Double.parseDouble(s.substring(start, p));
        }
    }

    /* ---------------- HTTP ---------------- */

    static String chat(Store db, String model, String system, JSONArray userContent) throws Exception {
        return chatX(db, model, system, userContent, null, 0, null);
    }

    static String chat(Store db, String model, String system, JSONArray userContent, String plainText) throws Exception {
        return chatX(db, model, system, userContent, plainText, 0, null);
    }

    /** 同一服务商的备用域名：手机 DNS 解析不到主域名时逐个试。 */
    public static java.util.List<String> altBases(String base) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.isEmpty()) out.add(b);
        // MiniMax 只有 api.minimax.cn 这一个地址，其余域名一律不走
        if (b.toLowerCase().contains("minimax")) {
            out.clear();
            out.add("https://api.minimax.cn/v1");
        }
        return out;
    }

    static boolean isNetErr(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.startsWith("域名解析失败") || m.startsWith("连接失败") || m.startsWith("请求超时");
    }

    /** maxOut>0 时限制输出长度；effort 只对支持的服务商生效（MiniMax：low/medium/high/xhigh/max）。 */
    static String chatX(Store db, String model, String system, JSONArray userContent, String plainText,
                        int maxOut, String effort) throws Exception {
        String first = db.apiBase();
        java.util.List<String> list = altBases(first);
        Exception last = null;
        StringBuilder tried = new StringBuilder();
        for (String b : list) {
            try {
                String out = doChat(db, b, model, system, userContent, plainText, maxOut, effort);
                if (!b.equals(first)) db.put("apiBase", b);   // 记住能用的那个
                return out;
            } catch (Exception e) {
                last = e;
                tried.append("\n· ").append(b).append("：")
                        .append(e.getMessage() == null ? "失败" : e.getMessage().split("\n")[0]);
                if (!isNetErr(e)) throw e;                    // 只有网络类错误才换域名
            }
        }
        throw new Exception(last == null ? "接口地址为空"
                : (last.getMessage() == null ? "请求失败" : last.getMessage()));
    }

    static String doChat(Store db, String baseIn, String model, String system, JSONArray userContent,
                         String plainText, int maxOut, String effort) throws Exception {
        String base = baseIn;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);

        JSONArray msgs = new JSONArray();
        if (system != null) {
            JSONObject s = new JSONObject();
            s.put("role", "system");
            s.put("content", system);
            msgs.put(s);
        }
        JSONObject u = new JSONObject();
        u.put("role", "user");
        if (userContent != null) u.put("content", userContent);
        else u.put("content", plainText == null ? "" : plainText);
        msgs.put(u);

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", msgs);
        // 不传 temperature：MiniMax M 系列固定为 1，传 0 会被拒
        if (base.toLowerCase().contains("minimax")) {
            if (effort != null && !effort.isEmpty()) body.put("reasoning_effort", effort);
            if (maxOut > 0) body.put("max_completion_tokens", maxOut);
        } else if (maxOut > 0) {
            body.put("max_tokens", maxOut);
        }

        String resp = httpJson(db.apiKey(), base + "/chat/completions", body.toString());
        JSONObject j = new JSONObject(resp);
        JSONObject use = j.optJSONObject("usage");
        if (use != null) {
            tokIn += use.optLong("prompt_tokens");
            tokOut += use.optLong("completion_tokens");
        }
        JSONArray ch = j.optJSONArray("choices");
        JSONObject c0 = ch == null ? null : ch.optJSONObject(0);
        JSONObject msg = c0 == null ? null : c0.optJSONObject("message");
        String content = msg == null ? "" : msg.optString("content", "");
        if (content == null || content.trim().isEmpty()) {
            String fin = c0 == null ? "" : c0.optString("finish_reason", "");
            throw new Exception("模型返回空内容"
                    + (fin.isEmpty() ? "" : "（finish_reason=" + fin + "）")
                    + " · 模型 " + model);
        }
        return content;
    }

    /* ---------------- 网络日志 ---------------- */

    static File logFile = null;

    public static void setLogFile(File f) { logFile = f; }

    static void log(String msg) {
        try {
            String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                    .format(new java.util.Date()) + " " + msg + "\n";
            if (logFile == null) return;
            FileOutputStream fo = new FileOutputStream(logFile, true);
            fo.write(line.getBytes("utf-8"));
            fo.flush();
            fo.close();
            if (logFile.length() > 200 * 1024) {   // 只留最近一段
                String all = new String(readAll(logFile), "utf-8");
                String keep = all.length() > 100000 ? all.substring(all.length() - 100000) : all;
                FileOutputStream fo2 = new FileOutputStream(logFile);
                fo2.write(keep.getBytes("utf-8"));
                fo2.close();
            }
        } catch (Exception ignored) {
        }
    }

    /** 系统 DNS 查不到时用的兜底 IP（api.minimax.cn 当前 A 记录池，证书为 *.minimax.cn）。 */
    static final String[] FALLBACK_IPS = {
            "8.153.111.26",
            "47.100.184.181",
            "8.153.72.102",
            "101.132.45.96",
            "139.196.165.158"
    };

    static String[] resolve(String hostName) {
        try {
            java.net.InetAddress[] as = java.net.InetAddress.getAllByName(hostName);
            String[] out = new String[as.length];
            for (int i = 0; i < as.length; i++) out[i] = as[i].getHostAddress();
            log("DNS " + hostName + " -> " + java.util.Arrays.toString(out));
            return out;
        } catch (Exception e) {
            log("DNS " + hostName + " 失败 " + e.getClass().getSimpleName()
                    + " " + (e.getMessage() == null ? "" : e.getMessage()));
            return new String[0];
        }
    }

    /** 域名正常连 → 失败按 IP 直连（SNI/Host 仍是域名）→ 每个目标重试，最后给出可回溯日志。 */
    static String httpJson(String key, String url, String payload) throws Exception {
        byte[] data = payload.getBytes("utf-8");
        java.net.URL u = new java.net.URL(url);
        String hostName = u.getHost();
        String path = u.getFile();

        String[] ips = resolve(hostName);
        java.util.List<String> targets = new java.util.ArrayList<>();
        targets.add(hostName);
        for (String ip : ips) if (!targets.contains(ip)) targets.add(ip);
        for (String ip : FALLBACK_IPS) if (!targets.contains(ip)) targets.add(ip);
        log("候选目标：" + targets);

        Exception last = null;
        for (String target : targets) {
            int tries = 1;
            for (int attempt = 1; attempt <= tries; attempt++) {
                long t0 = System.currentTimeMillis();
                try {
                    String r = httpOnce(key, target, hostName, path, data);
                    log("OK " + target + " " + u.getProtocol() + " 用时 " + (System.currentTimeMillis() - t0)
                            + "ms 请求 " + data.length + "B");
                    return r;
                } catch (Exception e) {
                    last = e;
                    log("失败 " + target + " 第" + attempt + "次 用时 " + (System.currentTimeMillis() - t0)
                            + "ms " + e.getClass().getSimpleName() + " "
                            + (e.getMessage() == null ? "" : e.getMessage()));
                    if (e.getMessage() != null && e.getMessage().startsWith("HTTP 4")) throw e;
                    try { Thread.sleep(500L * attempt); } catch (InterruptedException ignored) { }
                }
            }
        }
        String m = last == null ? "未知" : (last.getMessage() == null ? last.getClass().getSimpleName() : last.getMessage());
        String cls = last == null ? "" : last.getClass().getSimpleName();
        throw new Exception("连接失败：" + hostName + "\n" + cls + " " + m
                + "\n已试过域名与直连 IP，均不通。");
    }

    /** 单次请求。target 为域名或 IP；IP 直连时 SNI 与 Host 头仍用 hostName。 */
    static String httpOnce(String key, String target, String hostName, String path, byte[] data) throws Exception {
        boolean byIp = !target.equals(hostName);
        String spec = "https://" + target + path;
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(spec).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(180000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Authorization", "Bearer " + key);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Connection", "close");
        c.setFixedLengthStreamingMode(data.length);
        if (byIp) {
            c.setRequestProperty("Host", hostName);
            if (c instanceof javax.net.ssl.HttpsURLConnection) {
                javax.net.ssl.HttpsURLConnection hc = (javax.net.ssl.HttpsURLConnection) c;
                javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
                ctx.init(null, null, null);
                hc.setSSLSocketFactory(new SniFactory(ctx.getSocketFactory(), hostName));
                hc.setHostnameVerifier((h, session) ->
                        javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(hostName, session));
            }
        }
        java.io.OutputStream out = c.getOutputStream();
        try {
            out.write(data);
            out.flush();
        } finally {
            try { out.close(); } catch (Exception ignored) { }
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            BufferedReader br = new BufferedReader(new InputStreamReader(is, "utf-8"));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
        }
        c.disconnect();
        if (code >= 400) throw new Exception("HTTP " + code + (sb.length() > 0 ? " " + sb : ""));
        return sb.toString();
    }

    /** IP 直连时把 SNI 仍设成域名，证书按域名校验。 */
    static class SniFactory extends javax.net.ssl.SSLSocketFactory {
        private final javax.net.ssl.SSLSocketFactory base;
        private final String sni;

        SniFactory(javax.net.ssl.SSLSocketFactory base, String sni) {
            this.base = base;
            this.sni = sni;
        }

        public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
        public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }

        public java.net.Socket createSocket(java.net.Socket s, String host, int port, boolean autoClose)
                throws java.io.IOException { return base.createSocket(s, sni, port, autoClose); }

        public java.net.Socket createSocket(String host, int port) throws java.io.IOException {
            return base.createSocket(sni, port);
        }

        public java.net.Socket createSocket(String host, int port, java.net.InetAddress localHost, int localPort)
                throws java.io.IOException { return base.createSocket(sni, port, localHost, localPort); }

        public java.net.Socket createSocket(java.net.InetAddress host, int port) throws java.io.IOException {
            return base.createSocket(sni, port);
        }

        public java.net.Socket createSocket(java.net.InetAddress address, int port,
                                            java.net.InetAddress localAddress, int localPort)
                throws java.io.IOException { return base.createSocket(sni, port, localAddress, localPort); }
    }

    static String host(String url) {
        try {
            return new URL(url).getHost();
        } catch (Exception e) {
            return url;
        }
    }

    static byte[] readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    static String stripFence(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.startsWith("```")) {
            int i = t.indexOf('\n');
            if (i > 0) t = t.substring(i + 1);
            int j = t.lastIndexOf("```");
            if (j >= 0) t = t.substring(0, j);
        }
        return t.trim();
    }
}
