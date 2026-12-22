package com.yuesf.grader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** 全部模型调用：识别、独立求解、判分、解析生成、步骤复算。 */
public class Model {

    /**
     * 提示词版本：随提示词改动递增，写进记录用于将来的评测追溯。
     * v3：识别改成切条并行 + 按框重叠去重（老逻辑会把三分之二的题误删掉），
     * 旧缓存是缺题的，必须让缓存键失效重判。
     */
    public static final String PROMPT_VERSION = "2026.12.22-v3-分带去重";

    /**
     * 识别切成几条并行：整页一次识别在大图上要 60~120 秒，真机实测会顶到超时；
     * 分条后单条输出变短，墙钟时间明显下降。
     * 条数不能调大：服务端并发超过 3 条重识图请求会返回 529（集群过载）。
     */
    public static final int RECOGNIZE_BANDS = 3;

    /** 一次批改（或一次解析）累计的 token 用量，用于给用户看真实消耗。极速模式多条并行会并发累加。 */
    static long tokIn = 0, tokOut = 0;

    static synchronized void addUsage(long in, long out) {
        tokIn += in;
        tokOut += out;
    }

    /* ---------------- 分环节超时（毫秒） ---------------- */

    /** 识图：整页图片上传 + 多模态推理，大图 low effort 实测 78 秒，给足 120 秒。 */
    static final int TIMEOUT_RECOGNIZE = 120_000;
    /** 判分：M4 推理模型深度思考慢，一次求解判分可能要 60+ 秒，给足 120 秒。 */
    static final int TIMEOUT_JUDGE = 120_000;
    /** 解析：还原解题过程，步骤多，给 90 秒。 */
    static final int TIMEOUT_EXPLAIN = 90_000;
    /** 求解：M4 推理慢，同判分给足 120 秒。 */
    static final int TIMEOUT_SOLVE = 120_000;
    /** 拉模型列表：短请求。 */
    static final int TIMEOUT_MODELS = 30_000;
    /** 建连超时：网络不通时别干等。 */
    static final int TIMEOUT_CONNECT = 20_000;

    public static void resetUsage() { tokIn = 0; tokOut = 0; }
    public static long usageIn() { return tokIn; }
    public static long usageOut() { return tokOut; }

    /* ---------------- 提示词 ---------------- */

    static final String RECOGNIZE = "你是数学练习册识别器，只做识别，不判分。"
            + "只输出一个 JSON 对象，不要解释、不要代码块。只依据图片内容，看不清的字段返回空字符串，禁止猜测、禁止增补题目。"
            + "【核心规则】按「每一个可独立作答的小题」拆分，严禁把整块大题合并成一道："
            + "①口算/直接写得数区：每一个算式（如「8-0.7=」）算一道小题；"
            + "②竖式计算区：每一个竖式算一道小题，stem 写清算式（如「490÷24」）；"
            + "③填空题：每一个空算一道小题；④选择题：每一个小题算一道；⑤解答/应用题：整题算一道。"
            + "学生没有作答的小题也要识别出来，student_answer 返回空字符串。"
            + "从左上到右下逐行扫描，不要遗漏任何一道小题。"
            + "输出结构：{\"questions\":[{\"no\":1,\"group\":\"口算\",\"stem\":\"8-0.7=\","
            + "\"student_answer\":\"学生写的答案原文\",\"type\":\"计算\","
            + "\"box\":{\"x\":0.08,\"y\":0.12,\"w\":0.06,\"h\":0.025},"
            + "\"answer_box\":{\"x\":0.11,\"y\":0.12,\"w\":0.03,\"h\":0.025}}]}"
            + "no 从 1 开始按阅读顺序连续编号，一题一号，不跳号不重复。"
            + "group 填所属大题名称（如「口算」「竖式计算」「第3题」，便于分组展示）。"
            + "stem 写这道小题的题干原文，不要写整大题的说明文字。"
            + "type 从 选择|判断|填空|计算|解答 中选一个（需要写解题过程的题填解答）。"
            + "box 为归一化坐标（0~1），只框住这一个小题的题干与作答，不要框整块大题。"
            + "answer_box 也是归一化坐标，只框住学生手写答案那一小块（通常是算式等号右边/竖式结果）；"
            + "学生没写答案时 answer_box 为 null。勾叉要画在 answer_box 上，所以务必对准手写答案。";

    static final String SOLVE = "你是数学解题器。独立求解下列题目，不要参考任何学生答案（这里也不会给你）。"
            + "只输出 JSON：{\"answers\":[{\"no\":1,\"answer\":\"最终答案\"}]}"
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

    /** 解答题过程判分：逐行读学生的解题过程，输出过程是否成立、错在第几步、错因、评分点。 */
    static final String JUDGE_PROCESS = "你是初中数学阅卷老师。下面给你一道解答题的题干、标准答案和学生写的解题过程。"
            + "只输出 JSON：{\"verdict\":\"right|wrong|unsure\","
            + "\"process_ok\":true,\"error_step\":0,\"error_type\":\"概念不清|计算失误|审题偏差|步骤缺失|书写表达不规范 或空\","
            + "\"key_points\":[\"移项\",\"合并同类项\",\"代入求解\"],"
            + "\"missing_points\":[\"移项\"],"
            + "\"confidence\":0.0,\"reason\":\"一句话依据\"}"
            + "规则："
            + "1) process_ok 表示学生的解题过程本身是否成立（步骤之间接得上、没有硬伤）。"
            + "2) error_step 是学生第一步算错或写错的步骤序号（从1开始），没错写0。整道题没写则 verdict 必须是 unsure。"
            + "3) key_points 填这道题的关键步骤名称（只从 移项、合并同类项、代入求解、去分母、配方、辅助线、分类讨论 中选，没有就给空数组）。"
            + "4) missing_points 填学生过程里缺失的关键步骤（从 key_points 里挑）；一个不缺就给空数组。"
            + "5) 缺了关键步骤且答案也不对，error_type 填「步骤缺失」。"
            + "6) 最后结果算对了但过程有硬伤，verdict 仍是 wrong，reason 说明过程问题。"
            + "7) 无法确定时必须是 unsure，禁止硬判。";

    /**
     * 兜底判定：标准答案解不出来（如竖式谜题）但学生有作答时，让模型先独立求解再判断。
     * 强制 right/wrong 二分类，禁止 unsure——避免最后一题变成灰色「未批改」。
     */
    static final String JUDGE_FORCE = "你是数学阅卷老师。下面有一道题和学生填写的答案。"
            + "先在心里独立算出正确答案，再判断学生填的对不对。"
            + "只输出 JSON：{\"verdict\":\"right|wrong\",\"answer\":\"你算出的正确答案\",\"reason\":\"一句话依据\"}"
            + "规则：必须且只能选 right 或 wrong，禁止输出 unsure；"
            + "等价形式（0.5 与 1/2、带不带单位）判 right；只要学生填的与正确答案数学上不一致就判 wrong。";

    /** 快速模式：一次调用同时给出标准答案和判定，省掉独立求解那一次请求。 */
    static final String SOLVE_JUDGE = "你是数学解题判分器。对每道题：先独立算出标准答案，再与学生的作答比较；"
            + "不要因为学生写了什么就改变你的求解结果，标准答案必须由你自己算出。"
            + "只输出 JSON：{\"results\":[{\"no\":1,\"answer\":\"标准答案（最终结果）\","
            + "\"verdict\":\"right|wrong|unsure\","
            + "\"error_type\":\"概念不清|计算失误|审题偏差|步骤缺失|书写表达不规范 或空\","
            + "\"confidence\":0.0,\"reason\":\"一句话依据\"}]}"
            + "规则：等价形式（0.5 与 1/2、带不带单位）判 right；形式不同但数学上等价判 right；"
            + "无法确定必须是 unsure，禁止硬判。每一题都要返回一条，no 必须与输入一致。";

    static final String EXPLAIN = "你是讲解器。给你一道数学题和之前的参考答案。"
            + "请先独立重新求解，核对参考答案是否正确，再给出解题过程。"
            + "只输出 JSON：{\"answer\":\"你核对后的正确答案\",\"steps\":[{\"desc\":\"这一步做什么\",\"expr\":\"这一步的算式\",\"result\":\"这一步得出的结果\"}]}"
            + "要求："
            + "1) 每一步都要有 expr 算式；每一步 expr 只能写一个算式，禁止用分号、逗号把多个算式拼在同一格；"
            + "2) 顺着推到 answer，最后一步的结果必须等于 answer；"
            + "3) 系统会逐行复算每一步 expr 的等式，必须真的算得对，不能凑数；"
            + "4) 需要验算时只把求出的值代回原式算一遍、确认等式成立即可，"
            + "禁止写「≠」「!=」「约等于」「反例」或任何否定式结论，禁止自己引入题外数字；"
            + "5) 不要跳步，不要只给结论；步骤 3~7 步。";

    /** 极速模式没有存题干：解析时按题目框裁图，读题 + 求解 + 给步骤一次完成。 */
    static final String EXPLAIN_IMAGE = "你是数学讲解器。图片是试卷上的一道题（可能带一点相邻题或边距）。"
            + "请读出这道题的题干，算出正确答案，并给出解题步骤。"
            + "只输出 JSON：{\"stem\":\"题干原文\",\"answer\":\"正确答案\","
            + "\"steps\":[{\"desc\":\"这一步做什么\",\"expr\":\"这一步的算式\",\"result\":\"这一步得出的结果\"}]}"
            + "要求："
            + "1) stem 只写这一道题的题干，不要带题号和旁边其他题；"
            + "2) answer 必须是可直接比对的最终结果；"
            + "3) 每一步都要有 expr 算式；每一步 expr 只能写一个算式，必须真的算得对；"
            + "4) 最后一步的结果必须等于 answer；"
            + "5) 严禁写「≠」「!=」「约等于」「反例」或任何否定式结论；"
            + "6) 不要跳步，不要只给结论；步骤 3~7 步。";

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

        // 小题级识别：一页口算可能几十道，输出 token 必须放大，否则 JSON 被截断。
        // effort 用 low：识图只是提取题目文字与坐标，不需要深度推理；medium 会让 M3.1-Flash
        // 对大图思考 90+ 秒而超时（真机实测，极速模式用 low 则 30~78 秒稳定返回）。
        JSONObject j = chatJson(db, db.modelVision(), RECOGNIZE, content, null, 20000, "low", TIMEOUT_RECOGNIZE);
        JSONArray arr = j.optJSONArray("questions");
        return arr == null ? new JSONArray() : arr;
    }

    /** effort 只对支持的服务商生效：MiniMax 传 low/medium，快速模式用 low。 */
    public static JSONArray solve(Store db, JSONArray questions, String effort) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.optJSONObject(i);
            if (q == null) continue;
            sb.append("第").append(q.optInt("no")).append("题：").append(q.optString("stem")).append("\n");
        }
        sb.append("请逐题给出最终答案。上面每一条都是一道独立小题，每题都要给答案，不要漏。");
        JSONObject j = chatJson(db, db.modelText(), SOLVE, null, sb.toString(), 20000, effort, TIMEOUT_SOLVE);
        JSONArray a = j.optJSONArray("answers");
        return a == null ? new JSONArray() : a;
    }

    public static JSONObject judge(Store db, JSONObject q, String refAnswer) throws Exception {
        String user = "题干：" + q.optString("stem")
                + "\n标准答案（独立求解）：" + refAnswer
                + "\n学生作答：" + q.optString("student_answer");
        return chatJson(db, db.modelText(), JUDGE, null, user, 0, null, TIMEOUT_JUDGE);
    }

    /** 兜底判定：学生有作答但标准答案没解出来时，强制模型给出 right/wrong。 */
    public static JSONObject judgeForce(Store db, JSONObject q) throws Exception {
        String user = "题干：" + q.optString("stem")
                + "\n学生填写的答案：" + q.optString("student_answer")
                + "\n请独立求解后判断学生填的对不对，只输出一个 JSON。";
        return chatJson(db, db.modelText(), JUDGE_FORCE, null, user, 2000, "medium", TIMEOUT_JUDGE);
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
        JSONObject j = chatJson(db, db.modelText(), JUDGE_BATCH, null, sb.toString(), 20000, "medium", TIMEOUT_JUDGE);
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

    /** 快速模式：一次请求同时求解并判分，返回按题号索引的结果（含 answer 与 verdict）。 */
    public static JSONObject solveAndJudge(Store db, JSONArray items) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            sb.append("第").append(it.optInt("no")).append("题\n题干：").append(it.optString("stem"))
                    .append("\n学生作答：").append(it.optString("student")).append("\n\n");
        }
        JSONObject j = chatJson(db, db.modelText(), SOLVE_JUDGE, null, sb.toString(), 20000, "medium", TIMEOUT_JUDGE);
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

    /* ---------------- 分带识别：整页切条并行识别 ---------------- */

    /**
     * 统计每一行的墨水量（降采样到约 160 列宽，统计明显比纸面暗的像素）。
     * 用来在空白行处下刀切带：试卷各大题之间本来就有空隙，切在空隙上不会把一道题劈成两半。
     */
    static int[] rowInk(Bitmap bm) {
        final int W = bm.getWidth(), H = bm.getHeight();
        int[] ink = new int[H];
        int step = Math.max(1, W / 160);
        for (int y = 0; y < H; y++) {
            int n = 0;
            for (int x = 0; x < W; x += step) {
                int p = bm.getPixel(x, y);
                int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
                // 文字明显比纸面暗；阈值放高一点，免得把阴影和灰底算成墨水
                if ((r * 299 + g * 587 + b * 114) / 1000 < 170) n++;
            }
            ink[y] = n;
        }
        return ink;
    }

    /**
     * 分带识别：把整页切成若干条并行送识图模型，合并成整页的题目数组。
     * maxBands 是并发条数上限（服务端并发太高会返回 529，别调太大）。
     */
    public static JSONArray recognizeBanded(Store db, File img, int maxBands) throws Exception {
        return runBands(db, img, maxBands);
    }

    /**
     * 分带识别的公共实现：切条 → 并行识别 → 坐标换算 → 合并去重。
     */
    static JSONArray runBands(Store db, File img, int maxBands) throws Exception {
        Bitmap bm = BitmapFactory.decodeFile(img.getAbsolutePath());
        if (bm == null) throw new Exception("图片解码失败");
        final int W = bm.getWidth(), H = bm.getHeight();
        if (W <= 0 || H <= 0) throw new Exception("图片尺寸异常");

        int[] ink = rowInk(bm);
        int[] cuts = Bands.cutRows(ink, maxBands);
        List<int[]> ranges = new ArrayList<int[]>();
        int prev = 0;
        for (int c : cuts) {
            if (c > prev) ranges.add(new int[]{prev, c});
            prev = c;
        }
        if (prev < H) ranges.add(new int[]{prev, H});

        // 整页没内容（纯空白）的条直接跳过，不发请求：省时间也省 token
        final List<int[]> live = new ArrayList<int[]>();
        final List<Bitmap> strips = new ArrayList<Bitmap>();
        final List<Integer> inkRows = new ArrayList<Integer>();
        for (int i = 0; i < ranges.size(); i++) {
            int[] r = ranges.get(i);
            int rows = 0;
            for (int y = r[0]; y < r[1]; y++) if (ink[y] > 0) rows++;
            if (rows == 0) {
                log("第 " + (i + 1) + "/" + ranges.size() + " 条是空白，跳过");
                continue;
            }
            live.add(r);
            strips.add(Bitmap.createBitmap(bm, 0, r[0], W, r[1] - r[0]));
            inkRows.add(Integer.valueOf(rows));
        }
        if (live.isEmpty()) throw new Exception("这张图片上没有识别到任何内容，请换一张有题目的照片");

        final int total = live.size();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, total));
        List<Future<JSONArray>> futs = new ArrayList<Future<JSONArray>>();
        for (int i = 0; i < total; i++) {
            final int idx = i;
            final int[] r = live.get(i);
            final Bitmap strip = strips.get(i);
            final int rows = inkRows.get(i).intValue();
            futs.add(pool.submit(new Callable<JSONArray>() {
                public JSONArray call() throws Exception {
                    JSONArray arr = bandRun(db, strip, r[0], r[1], H, idx + 1, total, 0);
                    // 这一条明明有内容却什么都没识别出来 —— 不能再往下走，否则会静默丢题
                    if (arr.length() == 0 && rows >= (r[1] - r[0]) * Bands.INK_RATIO_NEED) {
                        throw new Exception("第 " + (idx + 1) + "/" + total
                                + " 条没能识别出题目（模型返回空），请重试或换一张更清晰的照片");
                    }
                    return arr;
                }
            }));
        }

        List<JSONObject> all = new ArrayList<JSONObject>();
        Exception firstErr = null;
        for (Future<JSONArray> f : futs) {
            try {
                JSONArray a = f.get();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o != null) all.add(o);
                }
            } catch (Exception e) {
                Throwable c = e.getCause() == null ? e : e.getCause();
                Exception ex = (c instanceof Exception) ? (Exception) c : new Exception(String.valueOf(c));
                if (firstErr == null) firstErr = ex;
                log("分条识别失败：" + ex.getMessage());
            }
        }
        pool.shutdown();
        // 有一条失败就整卷失败：宁可报错，也不能给一份缺题的批改结果
        if (firstErr != null) throw firstErr;
        return Bands.merge(all);
    }

    /**
     * 识别一条带。返回空就换更严格的提示重试一次；还是空就把这条上下二分各试一次。
     * 返回的条目坐标已经换算成整页归一化坐标。
     */
    static JSONArray bandRun(Store db, Bitmap strip, int top, int bottom, int H,
                             int label, int total, int depth) throws Exception {
        byte[] raw = jpeg(strip, 72);
        String hint = "这张图是整页试卷的第 " + label + "/" + total + " 条（从上到下），只输出落在这一条里的题。";
        JSONArray arr = callStrip(db, raw, hint, top, bottom, H);
        if (arr.length() > 0 || depth >= 2) return arr;

        // 换更严格的提示再试一次
        arr = callStrip(db, raw, hint
                + "注意：逐行扫描，把这一条里的每一道小题都列出来，一道都不能漏；这一条确实没有题才返回空数组。",
                top, bottom, H);
        if (arr.length() > 0) return arr;

        // 还是空：上下两半各识别一次
        int mid = top + (bottom - top) / 2;
        if (mid <= top || mid >= bottom) return arr;
        int w = strip.getWidth();
        JSONArray a = bandRun(db, Bitmap.createBitmap(strip, 0, 0, w, mid - top),
                top, mid, H, label, total, depth + 1);
        JSONArray b = bandRun(db, Bitmap.createBitmap(strip, 0, mid - top, w, bottom - mid),
                mid, bottom, H, label, total, depth + 1);
        JSONArray out = new JSONArray();
        for (int i = 0; i < a.length(); i++) out.put(a.opt(i));
        for (int i = 0; i < b.length(); i++) out.put(b.opt(i));
        return out;
    }

    /** 送一条图片去识别，并把坐标换算到整页。 */
    static JSONArray callStrip(Store db, byte[] raw, String hint,
                                int top, int bottom, int H) throws Exception {
        double oy = (double) top / H;
        double sy = (double) (bottom - top) / H;
        JSONArray out = new JSONArray();
        JSONArray arr = recognizeStrip(db, raw, hint);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject q = mapStripItem(arr.optJSONObject(i), oy, sy);
            if (q != null) out.put(q);
        }
        return out;
    }

    /** 识别一条分带，返回题目数组（坐标是这条图片自己的 0~1）。 */
    static JSONArray recognizeStrip(Store db, byte[] raw, String hint) throws Exception {
        JSONArray content = new JSONArray();
        JSONObject t = new JSONObject();
        t.put("type", "text");
        t.put("text", "识别这张试卷上的每一道题，给出题干、学生作答、题型和位置。" + hint);
        content.put(t);
        JSONObject im = new JSONObject();
        im.put("type", "image_url");
        JSONObject u = new JSONObject();
        u.put("detail", "high");
        u.put("url", "data:image/jpeg;base64," + Base64.encodeToString(raw, Base64.NO_WRAP));
        im.put("image_url", u);
        content.put(im);
        JSONObject j = chatJson(db, db.modelVision(), RECOGNIZE, content, null, 20000, "low", TIMEOUT_RECOGNIZE);
        JSONArray arr = j.optJSONArray("questions");
        return arr == null ? new JSONArray() : arr;
    }

    /** 把一条图片里的归一化坐标换算到整页。 */
    static JSONObject mapStripItem(JSONObject q, double oy, double sy) {
        if (q == null) return null;
        try {
            JSONObject box = q.optJSONObject("box");
            if (box != null) {
                JSONObject b = new JSONObject();
                b.put("x", box.optDouble("x", 0));
                b.put("y", oy + box.optDouble("y", 0) * sy);
                b.put("w", box.optDouble("w", 0));
                b.put("h", box.optDouble("h", 0) * sy);
                q.put("box", b);
            }
            JSONObject ab = q.optJSONObject("answer_box");
            if (ab != null) {
                JSONObject b = new JSONObject();
                b.put("x", ab.optDouble("x", 0));
                b.put("y", oy + ab.optDouble("y", 0) * sy);
                b.put("w", ab.optDouble("w", 0));
                b.put("h", ab.optDouble("h", 0) * sy);
                q.put("answer_box", b);
            }
            return q;
        } catch (Exception e) {
            return null;
        }
    }

    static byte[] jpeg(Bitmap bm, int quality) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bm.compress(Bitmap.CompressFormat.JPEG, quality, bos);
        return bos.toByteArray();
    }

    /* ---------------- 按图解析（极速模式没有存题干时用） ---------------- */

    /**
     * 按题目框裁图，调用识图模型读出题干/正确答案并生成步骤；
     * 和文本解析一样逐行复算，算错就把问题退回让模型改，最多 3 轮。
     * 返回 JSON：{stem, answer, steps}。
     */
    public static JSONObject explainFromImage(Store db, File img, JSONObject box) throws Exception {
        byte[] raw = cropJpeg(img, box, 0.25);
        String baseUser = "请读图回答，只输出 JSON。";
        String user = baseUser;
        String lastIssues = "", lastStem = "", lastAnswer = "";
        for (int attempt = 1; attempt <= 3; attempt++) {
            JSONArray content = new JSONArray();
            JSONObject t = new JSONObject();
            t.put("type", "text");
            t.put("text", user);
            content.put(t);
            JSONObject im = new JSONObject();
            im.put("type", "image_url");
            JSONObject u = new JSONObject();
            u.put("detail", "high");
            u.put("url", "data:image/jpeg;base64," + Base64.encodeToString(raw, Base64.NO_WRAP));
            im.put("image_url", u);
            content.put(im);
            String sys = attempt == 1 ? EXPLAIN_IMAGE
                    : (EXPLAIN_IMAGE + "\n这是第 " + attempt + " 次生成：上一版有复算不一致的步骤，"
                    + "这次必须逐条改正，只输出 JSON。");
            JSONObject j = chatJson(db, db.modelVision(), sys, content, null, 8000, "low", TIMEOUT_EXPLAIN);
            JSONArray steps = j.optJSONArray("steps");
            if (steps == null) steps = new JSONArray();
            String answer = j.optString("answer", "");
            String stem = j.optString("stem", "");
            // 含□ / 口算题以本地解出的答案为准
            String local = localAnswer(stem);
            if (local != null && !local.isEmpty()) answer = local;
            lastStem = stem;
            lastAnswer = answer;
            String issues = stepsIssue(steps, answer);
            if (issues.isEmpty()) {
                try { j.put("answer", answer); } catch (Exception ignored) { }
                return j;
            }
            lastIssues = issues;
            log("按图解析复算未过（第 " + attempt + " 次）：" + issues);
            user = baseUser + "\n正确答案是「" + answer + "」。上一版步骤有下面的问题，请逐条修正后重新输出完整 JSON：\n"
                    + issues;
        }
        // 兜底：本地按题干 + 正确答案构造一条成立的步骤
        JSONArray fb = fallbackSteps(lastStem, lastAnswer);
        if (fb != null && fb.length() > 0 && stepsIssue(fb, lastAnswer).isEmpty()) {
            JSONObject out = new JSONObject();
            try {
                out.put("stem", lastStem);
                out.put("answer", lastAnswer);
                out.put("steps", fb);
            } catch (Exception ignored) { }
            return out;
        }
        throw new Exception("步骤复算仍不一致：" + cut(lastIssues, 160));
    }

    /** 按归一化框从原图裁出题目区域（带 padRatio 边距）并压成 JPEG 字节。 */
    static byte[] cropJpeg(File img, JSONObject box, double padRatio) throws Exception {
        Bitmap bm = BitmapFactory.decodeFile(img.getAbsolutePath());
        if (bm == null) throw new Exception("图片解码失败");
        int W = bm.getWidth(), H = bm.getHeight();
        int x = 0, y = 0, w = W, h = H;
        if (box != null) {
            double bx = box.optDouble("x", 0), by = box.optDouble("y", 0);
            double bw = box.optDouble("w", 0), bh = box.optDouble("h", 0);
            if (bw > 0 && bh > 0) {
                int px = (int) (bx * W), py = (int) (by * H);
                int pw = (int) (bw * W), ph = (int) (bh * H);
                int padX = (int) (pw * padRatio) + 16, padY = (int) (ph * padRatio) + 16;
                int x1 = Math.max(0, px - padX), y1 = Math.max(0, py - padY);
                int x2 = Math.min(W, px + pw + padX), y2 = Math.min(H, py + ph + padY);
                if (x2 > x1 && y2 > y1) {
                    x = x1; y = y1; w = x2 - x1; h = y2 - y1;
                }
            }
        }
        Bitmap crop = (x == 0 && y == 0 && w == W && h == H) ? bm : Bitmap.createBitmap(bm, x, y, w, h);
        // 单道口算题裁出来可能只有几十像素，太小视觉模型看不清；等比放大到长边至少 480px 再送
        int cw = crop.getWidth(), ch = crop.getHeight();
        int ls = Math.max(cw, ch);
        if (ls > 0 && ls < 480) {
            float k = 480f / ls;
            Bitmap up = Bitmap.createScaledBitmap(crop, Math.max(1, Math.round(cw * k)),
                    Math.max(1, Math.round(ch * k)), true);
            if (up != crop) crop = up;
        }
        return jpeg(crop, 80);
    }

    /**
     * 生成解题步骤并重新核对正确答案：
     *  - 先让模型独立重新求解，返回它核对后的 answer；
     *  - 含□/口算题以本地解出的答案为准；
     *  - 每一步都本地复算，算错就把具体问题退回给模型改，最多 3 轮；
     *  - 3 轮仍不对时用本地兜底构造正确步骤，再不行明确报错。
     * 返回 JSON：{answer, steps}。
     */
    public static JSONObject explain(Store db, JSONObject q, String answer) throws Exception {
        String local = localAnswer(q.optString("stem"));
        if (local != null && !local.isEmpty()) answer = local;
        String given = answer == null ? "" : answer;
        String baseUser = "题目：" + q.optString("stem") + "\n之前的参考答案：" + given
                + "\n请独立重新求解核对，并还原解题过程。";
        String user = baseUser;
        String finalAns = given;
        String lastIssues = "";
        for (int attempt = 1; attempt <= 3; attempt++) {
            String sys = attempt == 1 ? EXPLAIN
                    : (EXPLAIN + "\n这是第 " + attempt + " 次生成：上一版有复算不一致的步骤，"
                    + "这次必须逐条改正，所有等式都要真正成立，仍然只输出 JSON。");
            JSONObject j = chatJson(db, db.modelText(), sys, null, user, 8000, "low", TIMEOUT_EXPLAIN);
            JSONArray steps = j.optJSONArray("steps");
            if (steps == null) steps = new JSONArray();
            String modelAns = j.optString("answer", "");
            // 本地能解的以本地为准；否则采用模型重新核对后的答案，最后退回原参考答案
            if (local != null && !local.isEmpty()) finalAns = local;
            else if (!modelAns.trim().isEmpty()) finalAns = modelAns.trim();
            else finalAns = given;
            String issues = stepsIssue(steps, finalAns);
            if (issues.isEmpty()) {
                try { j.put("answer", finalAns); } catch (Exception ignored) { }
                return j;
            }
            lastIssues = issues;
            log("解析步骤复算未过（第 " + attempt + " 次）：" + issues);
            user = "题目：" + q.optString("stem") + "\n核对后的正确答案：" + finalAns
                    + "\n\n上一版生成的步骤有下面的问题，请逐条修正后重新输出完整 JSON（含 answer 与 steps）：\n"
                    + issues;
        }
        // 3 轮都改不对：本地按题干 + 正确答案构造一条必然成立的步骤
        JSONArray fb = fallbackSteps(q.optString("stem"), finalAns);
        if (fb != null && fb.length() > 0 && stepsIssue(fb, finalAns).isEmpty()) {
            log("解析步骤 3 轮未过，已用本地兜底构造正确步骤");
            JSONObject out = new JSONObject();
            try {
                out.put("answer", finalAns);
                out.put("steps", fb);
            } catch (Exception ignored) { }
            return out;
        }
        throw new Exception("步骤复算仍不一致：" + cut(lastIssues, 160));
    }

    /**
     * 本地兜底：把正确答案代回题干，构造一条「等式成立」的正确步骤。
     * 只处理能本地可靠复算的题（口算 / 含□填空 / 带余除法），其余返回 null 交给模型。
     * 构造出的 expr 一律经 eval 验证成立，result 一律等于正确答案。
     */
    static JSONArray fallbackSteps(String stemRaw, String answer) {
        if (stemRaw == null || answer == null) return null;
        String stem = Grade.toHalf(stemRaw.trim());
        String ans = Grade.toHalf(answer.trim());
        if (stem.isEmpty() || ans.isEmpty()) return null;
        String expr = null;
        String desc = "代入验算";

        String n = normExpr(stem);
        String a = normExpr(ans);
        Double val = numValue(ans);

        // 带余除法：题干 "490÷24"，答案 "20……10" → 24×20+10=490
        int rd = a.indexOf("..");
        if (rd > 0 && n.indexOf('/') > 0 && n.indexOf('=') < 0) {
            Double quo = eval(a.substring(0, rd)), rem = eval(a.substring(rd + 2));
            String[] ab = n.split("/");
            Double div = eval(ab[0]), d = eval(ab[ab.length - 1]);
            if (quo != null && rem != null && div != null && d != null && d != 0) {
                expr = fmt(d) + "×" + fmt(quo) + "+" + fmt(rem) + "=" + fmt(div);
                desc = "验算：除数×商+余数=被除数";
            }
        }
        // 含□填空：把 □ 换成答案，直接得到成立的等式
        if (expr == null && stem.indexOf('□') >= 0 && val != null) {
            String cand = stem.replace("□", fmt(val));
            if (localVerify(stem, ans) != null && evalEqOk(cand)) {
                expr = cand;
                desc = "把 " + fmt(val) + " 代入□，等式成立";
            }
        }
        // 口算 / 末尾等号：题干 + 答案拼成完整等式
        if (expr == null && stem.endsWith("=") && val != null) {
            String cand = stem + fmt(val);
            if (evalEqOk(cand)) {
                expr = cand;
                desc = "直接计算";
            }
        }
        if (expr == null) return null;

        JSONArray steps = new JSONArray();
        JSONObject s = new JSONObject();
        try {
            s.put("desc", desc);
            s.put("expr", expr);
            // 用答案原文（非纯数值）：带余除法 20……10 这类，numValue 取不到值，
            // 终值校验两边都是 null 会跳过；展示时也保留完整答案。
            s.put("result", answer.trim());
        } catch (Exception e) {
            return null;
        }
        steps.put(s);
        return steps;
    }

    /** 等式的每一段都能 eval 且相邻相等，才算本地构造成功。先用 normExpr 归一化括号/运算符。 */
    static boolean evalEqOk(String eq) {
        if (eq == null || eq.indexOf('=') < 0) return false;
        String[] segs = normExpr(eq).split("=");
        Double prev = null;
        for (String seg : segs) {
            Double v = eval(seg);
            if (v == null) return false;
            if (prev != null && !numClose(prev, v)) return false;
            prev = v;
        }
        return true;
    }

    /** 解答题过程判分：逐行读解题过程，输出过程是否成立、错在第几步、错因与评分点。 */
    public static JSONObject judgeProcess(Store db, JSONObject q, String refAnswer, String process)
            throws Exception {
        String user = "题干：" + q.optString("stem")
                + "\n标准答案：" + refAnswer
                + "\n学生作答（可能是空或只有最终答案）：" + q.optString("student_answer")
                + "\n学生写的解题过程：\n" + (process == null ? "" : process);
        return chatJson(db, db.modelText(), JUDGE_PROCESS, null, user, 4000, "medium", TIMEOUT_JUDGE);
    }

    /* ---------------- 本地确定性验算 ---------------- */

    /** 本地验算结论：verdict 为 right/wrong，ref 是本地算出的标准答案，无法验算返回 null。 */
    public static class LocalResult {
        public final String verdict;
        public final String ref;
        public final String reason;

        LocalResult(String verdict, String ref, String reason) {
            this.verdict = verdict;
            this.ref = ref;
            this.reason = reason;
        }
    }

    /** 算式归一化：全角转半角、中文运算符/括号/余数号转 ASCII，去空格。 */
    static String normExpr(String s) {
        if (s == null) return "";
        return Grade.toHalf(s.trim())
                .replace("×", "*").replace("÷", "/").replace("－", "-").replace("＋", "+")
                .replace("［", "(").replace("］", ")").replace("（", "(").replace("）", ")")
                .replace("[", "(").replace("]", ")")
                .replace("…", ".").replace("余", ".")
                .replaceAll("\\.{2,}", "..")   // 余数分隔符统一成 ..
                .replaceAll("\\s+", "");
    }

    /** 数字格式化：整数不带小数点，小数去掉末尾 0。 */
    static String fmt(Double v) {
        if (v == null) return "";
        if (Math.abs(v - Math.rint(v)) < 1e-9) return String.valueOf((long) Math.rint(v));
        String s = String.format(java.util.Locale.US, "%.6f", v);
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /* ---------------- 本地求解：口算结果 / 含□等式求□ ---------------- */

    /**
     * 本地按题干求正确答案：
     *  - 含一个□的等式：解出□的值（如 (420-168)÷□÷2=3 → 42）；
     *  - 以等号结尾的口算：直接算出结果（如 8-0.7= → 7.3）。
     * 只做不含字母、只有一个未知数的四则运算；算不了返回 null 交给模型。
     * 结果一定代回原式验算过，保证正确。
     */
    public static String localAnswer(String stemRaw) {
        String stem = normExpr(stemRaw);
        if (stem.isEmpty()) return null;
        if (stem.indexOf('□') >= 0) {
            if (countChar(stem, '□') != 1) return null;
            Double x = solveBlank(stem);
            return x == null ? null : fmt(x);
        }
        if (stem.endsWith("=") && stem.lastIndexOf('=') == stem.length() - 1 && stem.length() > 1) {
            Double v = eval(stem.substring(0, stem.length() - 1));
            return v == null ? null : fmt(v);
        }
        return null;
    }

    static int countChar(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }

    /** 解含一个□的等式（支持链式等式，如 □×8=32+79=111）。返回 null 表示非线性/含字母/算不了。 */
    static Double solveBlank(String stem) {
        try {
            String[] segs = stem.split("=");
            if (segs.length < 2) return null;
            Rat left = new RatParser(segs[0]).parseAll();
            Rat right = new RatParser(segs[1]).parseAll();
            if (left == null || right == null) return null;
            // left = right → left.num*right.den - right.num*left.den = 0
            double[] pL = mulQuad(left.na, left.nb, right.da, right.db);
            double[] pR = mulQuad(right.na, right.nb, left.da, left.db);
            double c2 = pL[0] - pR[0], c1 = pL[1] - pR[1], c0 = pL[2] - pR[2];
            double scale = Math.max(1, Math.max(Math.abs(c2), Math.max(Math.abs(c1), Math.abs(c0))));
            if (Math.abs(c2) > 1e-9 * scale) return null;    // 出现 x²，非线性
            if (Math.abs(c1) < 1e-12 * scale) return null;   // 无解或恒等
            double x = -c0 / c1;
            if (Double.isNaN(x) || Double.isInfinite(x) || Math.abs(x) > 1e9) return null;
            // 代回所有段（含链式等式）逐段验算
            String xs = fmt(x);
            Double prev = null;
            for (String seg : segs) {
                Double v = eval(seg.replace("□", xs));
                if (v == null) return null;
                if (prev != null && !numClose(prev, v)) return null;
                prev = v;
            }
            return x;
        } catch (Exception e) {
            return null;
        }
    }

    /** 有理线性表达式 (na*x+nb)/(da*x+db)，x 为 □。 */
    static class Rat {
        final double na, nb, da, db;
        Rat(double na, double nb, double da, double db) {
            this.na = na; this.nb = nb; this.da = da; this.db = db;
        }
        static Rat constant(double v) { return new Rat(0, v, 0, 1); }
        static Rat variable() { return new Rat(1, 0, 0, 1); }
    }

    /** (a1 x+b1)(a2 x+b2) 的二次项非零则返回 null（超出有理线性范围）。 */
    static double[] mulLinear(double a1, double b1, double a2, double b2) {
        if (Math.abs(a1 * a2) > 1e-12) return null;
        return new double[]{a1 * b2 + a2 * b1, b1 * b2};
    }

    static double[] mulQuad(double a1, double b1, double a2, double b2) {
        return new double[]{a1 * a2, a1 * b2 + a2 * b1, b1 * b2};
    }

    static Rat ratAdd(Rat x, Rat y, int sign) {
        double[] p1 = mulLinear(x.na, x.nb, y.da, y.db);
        double[] p2 = mulLinear(y.na, y.nb, x.da, x.db);
        double[] den = mulLinear(x.da, x.db, y.da, y.db);
        if (p1 == null || p2 == null || den == null) return null;
        return new Rat(p1[0] + sign * p2[0], p1[1] + sign * p2[1], den[0], den[1]);
    }

    static Rat ratMul(Rat x, Rat y, boolean divide) {
        double[] n, d;
        if (divide) {
            n = mulLinear(x.na, x.nb, y.da, y.db);
            d = mulLinear(x.da, x.db, y.na, y.nb);
        } else {
            n = mulLinear(x.na, x.nb, y.na, y.nb);
            d = mulLinear(x.da, x.db, y.da, y.db);
        }
        if (n == null || d == null) return null;
        if (Math.abs(d[0]) < 1e-12 && Math.abs(d[1]) < 1e-12) return null;
        return new Rat(n[0], n[1], d[0], d[1]);
    }

    static class RatParser {
        final String s;
        int p = 0;
        RatParser(String s) { this.s = s; }

        Rat parseAll() {
            if (s == null || s.isEmpty()) return null;
            Rat r = expr();
            return (r == null || p != s.length()) ? null : r;
        }

        Rat expr() {
            Rat v = term();
            if (v == null) return null;
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == '+') { p++; Rat r = term(); if (r == null) return null; v = ratAdd(v, r, 1); }
                else if (c == '-') { p++; Rat r = term(); if (r == null) return null; v = ratAdd(v, r, -1); }
                else break;
                if (v == null) return null;
            }
            return v;
        }

        Rat term() {
            Rat v = factor();
            if (v == null) return null;
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == '*') { p++; Rat r = factor(); if (r == null) return null; v = ratMul(v, r, false); }
                else if (c == '/') { p++; Rat r = factor(); if (r == null) return null; v = ratMul(v, r, true); }
                else break;
                if (v == null) return null;
            }
            return v;
        }

        Rat factor() {
            if (p >= s.length()) return null;
            char c = s.charAt(p);
            if (c == '-') { p++; Rat r = factor(); if (r == null) return null; return ratAdd(Rat.constant(0), r, -1); }
            if (c == '+') { p++; return factor(); }
            if (c == '(') {
                p++;
                Rat r = expr();
                if (r == null || p >= s.length() || s.charAt(p) != ')') return null;
                p++;
                return r;
            }
            if (c == '□') { p++; return Rat.variable(); }
            if (Character.isDigit(c) || c == '.') {
                int st = p;
                while (p < s.length() && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '.')) p++;
                try { return Rat.constant(Double.parseDouble(s.substring(st, p))); }
                catch (Exception e) { return null; }
            }
            return null;
        }
    }

    /**
     * 本地验算：把学生答案代入题干算式，验证等式是否成立。
     * 只处理能本地可靠计算的题（口算、竖式带余、含□填空）；处理不了返回 null 交给模型。
     * 本地结果不随模型 temperature 漂移，是消除「同一张卷子三次结果不一样」的关键。
     */
    public static LocalResult localVerify(String stemRaw, String ansRaw) {
        if (stemRaw == null || ansRaw == null) return null;
        String ans = normExpr(ansRaw);
        String stem = normExpr(stemRaw);
        if (ans.isEmpty() || stem.isEmpty() || "null".equalsIgnoreCase(ans)) return null;

        // ① 带余除法：题干 "490÷24"，答案 "20……10"（归一化后 20..10）
        int rd = ans.indexOf("..");
        if (rd > 0 && stem.indexOf('/') > 0 && stem.indexOf('=') < 0) {
            Double q = eval(ans.substring(0, rd));
            Double r = eval(ans.substring(rd + 2));
            String[] ab = stem.split("/");
            Double dividend = eval(ab[0]);
            Double divisor = eval(ab[ab.length - 1]);
            if (q != null && r != null && dividend != null && divisor != null && divisor != 0) {
                boolean ok = Math.abs(divisor * q + r - dividend) < 1e-6 && r >= 0 && r < divisor;
                return new LocalResult(ok ? "right" : "wrong", fmt(q) + "……" + fmt(r),
                        ok ? "本地验算：除数×商+余数=被除数" : "本地验算：带余除法不成立");
            }
        }

        // ② 构造等式：含□就代入学生答案；末尾等号（口算）就把答案补上
        boolean hasBlank = stem.indexOf('□') >= 0;
        String eq;
        if (hasBlank) {
            String av = ans;
            Double num = numValue(ans);
            if (num != null) av = fmt(num);
            eq = stem.replace("□", av);
        } else if (stem.endsWith("=")) {
            eq = stem + ans;
        } else {
            return null;
        }
        if (eq.indexOf('=') < 0) return null;

        // 含□题的标准答案是「□ 里应填的值」，必须本地解出来；
        // 不能把学生答案代进去算出的等式值当标准答案（那会把解析带到错误答案上）。
        String solved = hasBlank ? localAnswer(stemRaw) : null;

        // ③ 链式等式逐段求值，每段都要相等（如 32+79=111=111）
        String[] segs = eq.split("=");
        Double prev = null;
        for (String seg : segs) {
            if (seg.isEmpty()) return null;
            Double v = eval(seg);
            if (v == null) return null;   // 有算不出来的段 → 交模型，不硬判
            if (prev != null && !numClose(v, prev)) {
                String ref;
                if (hasBlank) ref = solved == null ? "" : solved;
                else ref = fmt(prev);
                return new LocalResult("wrong", ref, "本地验算：等式两边不相等");
            }
            prev = v;
        }
        String ref;
        if (hasBlank) ref = solved == null ? ans : solved;
        else ref = fmt(prev);
        return new LocalResult("right", ref, "本地验算：等式成立");
    }

    static String cut(String s) { return cut(s, 120); }

    static String cut(String s, int n) {
        if (s == null) return "";
        String t = s.replace("\n", " ").replace("\r", " ").trim();
        return t.length() > n ? t.substring(0, n) + "…" : t;
    }

    /** 解析模型返回的 JSON：容忍 ``` 围栏、前后夹杂解释文字；失败时抛带原文的异常。 */
    static JSONObject parseJson(String out) throws Exception {
        String t = stripFence(out);
        try { return new JSONObject(t); } catch (Exception ignored) { }
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        if (a >= 0 && b > a) {
            try { return new JSONObject(t.substring(a, b + 1)); } catch (Exception ignored) { }
        }
        throw new Exception("模型返回的不是 JSON（前 200 字）：" + cut(out, 200));
    }

    /** 发一次请求并解析 JSON；解析失败按文档要求重试一次（提示词加强）。timeoutMs 为该环节读超时。 */
    static JSONObject chatJson(Store db, String model, String system, JSONArray userContent,
                               String plainText, int maxOut, String effort, int timeoutMs) throws Exception {
        String out = chatX(db, model, system, userContent, plainText, maxOut, effort, timeoutMs);
        try {
            return parseJson(out);
        } catch (Exception e) {
            log("JSON 解析失败，重试一次：" + cut(out, 600));
            String out2 = chatX(db, model,
                    (system == null ? "" : system + "\n")
                            + "再次强调：只输出一个 JSON 对象，不要任何解释文字，不要代码块。",
                    userContent, plainText, maxOut, effort, timeoutMs);
            return parseJson(out2);
        }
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
                String ml = model == null ? "" : model.toLowerCase();
                boolean isMm = b.toLowerCase().contains("minimax")
                        || ml.contains("m4") || ml.contains("m3.1") || ml.contains("minimax");
                if (isMm) {
                    // 推理模型：思考 token 计入上限，32 会被吃光导致 content 为空、探测误判不可用。
                    // 给足额度 + low effort，探测"只回复两个字"用不着深度思考。
                    body.put("reasoning_effort", "low");
                    body.put("max_completion_tokens", 2000);
                } else {
                    body.put("max_tokens", 32);
                }
                String resp = httpJson(key, b + "/chat/completions", body.toString(), TIMEOUT_MODELS);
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

    /** 把学生作答/标准答案解析成数值：支持 0.5、1/2、50%、x=4、带单位；不是纯数值返回 null。 */
    public static Double numValue(String s) {
        if (s == null) return null;
        // 先转半角：中文卷面上「０.５」「＋」这类全角写法很常见
        String t = Grade.toHalf(s.trim()).replace("＝", "=").replace("×", "*").replace("÷", "/")
                .replace("（", "(").replace("）", ")")
                .replace("，", ",").replace("。", "").replaceAll("\\s+", "");
        // 去掉常见单位（与 MainActivity.norm 保持一致）
        t = t.replace("厘米", "").replace("毫米", "").replace("分米", "").replace("千米", "")
                .replace("元", "").replace("°", "").replace("度", "").replace("米", "");
        if (t.isEmpty()) return null;
        boolean pct = t.endsWith("%");
        if (pct) t = t.substring(0, t.length() - 1);
        // 只接受单字母等式，如 x=4；2x=8 之类保持无法自动解析，交给模型
        if (t.length() >= 2 && t.charAt(1) == '=' && Character.isLetter(t.charAt(0))) t = t.substring(2);
        Double v = eval(t);
        if (v == null) return null;
        return pct ? v / 100.0 : v;
    }

    /** 两个答案是否数值等价（0.5 = 1/2 = 50%，允许四舍五入误差）。 */
    public static boolean numEqual(String a, String b) {
        Double x = numValue(a), y = numValue(b);
        if (x == null || y == null) return false;
        double diff = Math.abs(x - y);
        double tol = 5e-3 + 1e-6 * Math.max(Math.abs(x), Math.abs(y));
        return diff <= tol;
    }

    /** 返回 true=算对，false=算错，null=含字母等无法自动校验。 */
    public static Boolean verify(String expr, String result) {
        try {
            if (expr == null || expr.trim().isEmpty()) return null;
            // 模型有时把多个算式塞进同一个 expr（分号/逗号隔开），逐个校验。
            // 任何一个算式算错或自相矛盾，整步判错隐藏，不让错误步骤漏给用户。
            String[] parts = expr.split("[;；,，]");
            boolean verified = false;
            boolean wrong = false;
            for (String raw : parts) {
                String p = raw.trim();
                if (p.isEmpty()) continue;
                // 「≠」表示这一步自己否定自己（如 252÷42÷2=3；…≈68≠3），前后矛盾，直接判错
                if (p.indexOf('≠') >= 0 || p.contains("!=")) return false;
                String[] sides = p.split("[=≈]");
                if (sides.length < 2) {
                    // 无等号的算式：沿用 result 作期望值
                    if (result == null || result.trim().isEmpty()) continue;
                    Double a = eval(p), b = eval(result);
                    if (a == null || b == null) continue;
                    if (!numClose(a, b)) wrong = true; else verified = true;
                    continue;
                }
                // 链式等式逐段求值，相邻两段必须相等
                Double prev = null;
                boolean ok = true;
                for (String side : sides) {
                    Double v = eval(side);
                    if (v == null) { ok = false; break; }   // 含 □ 等符号，无法本地复算
                    if (prev != null && !numClose(prev, v)) { wrong = true; ok = false; break; }
                    prev = v;
                }
                if (ok && prev != null) verified = true;
            }
            if (wrong) return false;
            return verified ? true : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 允许四舍五入误差：1/3 与 0.33、π 与 3.14 不应被判成算错。 */
    static boolean numClose(double a, double b) {
        double tol = 5e-3 + 1e-6 * Math.max(Math.abs(a), Math.abs(b));
        return Math.abs(a - b) <= tol;
    }

    /**
     * 与 verify 同一套规则，但返回「这一步为什么复算不成立」，用于把具体问题退回给模型改。
     * 能通过、或含字母/□ 无法自动复算时返回 null。
     */
    static String verifyWhy(String expr, String result) {
        try {
            if (expr == null || expr.trim().isEmpty()) return null;
            String[] parts = expr.split("[;；,，]");
            for (String raw : parts) {
                String p = raw.trim();
                if (p.isEmpty()) continue;
                if (p.indexOf('≠') >= 0 || p.contains("!="))
                    return "出现「≠ / !=」否定式，等于自己推翻了前面的计算";
                String[] sides = p.split("[=≈]");
                if (sides.length < 2) {
                    if (result == null || result.trim().isEmpty()) continue;
                    Double a = eval(p), b = eval(result);
                    if (a != null && b != null && !numClose(a, b))
                        return "算式 " + p + " = " + fmt(a) + "，与这步写的结果 " + result + " 不符";
                    continue;
                }
                Double prev = null;
                String prevSide = null;
                for (String side : sides) {
                    Double v = eval(side);
                    if (v == null) { prev = null; break; }   // 含字母/□，无法本地复算
                    if (prev != null && !numClose(prev, v))
                        return prevSide + " = " + fmt(prev) + "，但 " + side + " = " + fmt(v) + "，两边不相等";
                    prev = v;
                    prevSide = side;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 步骤里是否得出了与已知正确答案一致的结果；没有则返回说明（只有两边都是纯数值时才判断）。 */
    public static String finalAnswerIssue(JSONArray steps, String answer) {
        if (steps == null || answer == null || answer.trim().isEmpty()) return null;
        Double target = numValue(answer);
        if (target == null) return null;
        String lastNum = null;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) continue;
            Double got = numValue(s.optString("result", ""));
            String shown = s.optString("result", "");
            if (got == null) {
                String expr = s.optString("expr", "");
                int eq = expr.lastIndexOf('=');
                if (eq >= 0 && eq < expr.length() - 1) {
                    got = numValue(expr.substring(eq + 1));
                    shown = expr.substring(eq + 1);
                }
            }
            if (got == null) continue;
            lastNum = shown.trim();
            if (numClose(got, target)) return null;
        }
        if (lastNum == null) return null;
        return "步骤里没有得出与正确答案「" + answer + "」一致的结果（最后算出的是「" + lastNum + "」）";
    }

    /** 检查整组步骤：返回每一处复算/终值问题；空串表示全部通过。 */
    public static String stepsIssue(JSONArray steps, String answer) {
        if (steps == null || steps.length() == 0) return "没有返回任何步骤";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) continue;
            String why = verifyWhy(s.optString("expr", ""), s.optString("result", ""));
            if (why != null) {
                sb.append("第 ").append(i + 1).append(" 步（")
                        .append(cut(s.optString("expr", ""), 60)).append("）：").append(why).append("\n");
            }
        }
        String fin = finalAnswerIssue(steps, answer);
        if (fin != null) sb.append(fin).append("\n");
        return sb.toString().trim();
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
        return chatX(db, model, system, userContent, null, 0, null, TIMEOUT_JUDGE);
    }

    static String chat(Store db, String model, String system, JSONArray userContent, String plainText) throws Exception {
        return chatX(db, model, system, userContent, plainText, 0, null, TIMEOUT_JUDGE);
    }

    /** 同一服务商的备用域名：手机 DNS 解析不到主域名时逐个试。 */
    public static java.util.List<String> altBases(String base) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.isEmpty()) out.add(b);
        // 只纠正已知失效的 MiniMax 老域名，自定义/代理地址保持原样
        String low = b.toLowerCase();
        if (low.contains("minimax.chat") || low.contains("minimaxi")) {
            out.clear();
            out.add("https://api.minimax.cn/v1");
        }
        return out;
    }

    /** 补全常见写法：去掉结尾斜杠；只有域名没有路径时补 /v1。 */
    public static String normBase(String base) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        try {
            java.net.URL u = new java.net.URL(b);
            String p = u.getPath();
            if (p == null || p.isEmpty() || "/".equals(p)) b = b + "/v1";
        } catch (Exception ignored) { }
        return b;
    }

    static boolean isNetErr(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.startsWith("域名解析失败") || m.startsWith("连接失败") || m.startsWith("请求超时");
    }

    /** maxOut>0 时限制输出长度；effort 只对支持的服务商生效（MiniMax：low/medium/high/xhigh/max）。 */
    static String chatX(Store db, String model, String system, JSONArray userContent, String plainText,
                        int maxOut, String effort, int timeoutMs) throws Exception {
        String first = db.apiBase();
        java.util.List<String> list = altBases(first);
        Exception last = null;
        StringBuilder tried = new StringBuilder();
        for (String b : list) {
            try {
                String out = doChat(db, b, model, system, userContent, plainText, maxOut, effort, timeoutMs);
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
                         String plainText, int maxOut, String effort, int timeoutMs) throws Exception {
        String base = normBase(baseIn);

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
        // 不传 temperature：MiniMax 系列固定为 1，传 0 会被拒。
        // M4 / M3.1-Flash 是推理模型：思考 token 计入 max_completion_tokens，
        // 且不传 reasoning_effort 时默认 max 深度思考——额度给小了会把 content 挤空
        // （finish_reason=length），表现为「模型返回空内容 / 输出被截断」。
        // 既按域名也按模型名判断，用户填代理/自定义域名时也能正确设参。
        String ml = model == null ? "" : model.toLowerCase();
        boolean isMm = base.toLowerCase().contains("minimax")
                || ml.contains("m4") || ml.contains("m3.1") || ml.contains("minimax");
        if (isMm) {
            // effort 为空时给 low 兜底：M4 默认 max 又慢又占额度，判分这种题用不上深度思考
            String eff = (effort == null || effort.isEmpty()) ? "low" : effort;
            body.put("reasoning_effort", eff);
            // 推理模型输出额度保底：思考先吃掉一部分，留给 content 的空间必须够。
            // 即使调用方传 0（不限制）也设保底，避免 M4 默认值偏小把 content 挤空。
            body.put("max_completion_tokens", Math.max(maxOut, 8000));
        } else if (maxOut > 0) {
            body.put("max_tokens", maxOut);
        }

        log("REQ " + base + " model=" + model + (effort != null && !effort.isEmpty() ? " effort=" + effort : "")
                + (userContent != null ? " [image]" : " " + cut(plainText, 80)));
        long t0 = System.currentTimeMillis();
        String resp = httpJson(db.apiKey(), base + "/chat/completions", body.toString(), timeoutMs);
        long ms = System.currentTimeMillis() - t0;
        JSONObject j = new JSONObject(resp);

        JSONObject err = j.optJSONObject("error");
        if (err != null) {
            throw new Exception("接口返回错误：" + err.optString("message", err.toString()));
        }

        JSONObject use = j.optJSONObject("usage");
        long callIn = 0, callOut = 0;
        if (use != null) {
            callIn = use.optLong("prompt_tokens");
            callOut = use.optLong("completion_tokens");
            addUsage(callIn, callOut);
        }
        log("RESP " + ms + "ms in=" + callIn + " out=" + callOut + " " + cut(resp, 700));
        JSONArray ch = j.optJSONArray("choices");
        if (ch == null) throw new Exception("返回里没有 choices：" + cut(resp, 300));
        JSONObject c0 = ch.optJSONObject(0);
        JSONObject msg = c0 == null ? null : c0.optJSONObject("message");
        String content = msg == null ? "" : msg.optString("content", "");
        String fin = c0 == null ? "" : c0.optString("finish_reason", "");
        if (content == null || content.trim().isEmpty()) {
            if ("length".equals(fin)) {
                throw new Exception("输出被截断（finish_reason=length，max_completion_tokens="
                        + maxOut + " 不够）· 模型 " + model);
            }
            throw new Exception("模型返回空内容"
                    + (fin.isEmpty() ? "" : "（finish_reason=" + fin + "）")
                    + " · 模型 " + model);
        }
        if ("length".equals(fin)) log("WARN finish_reason=length，JSON 可能不完整");
        return content;
    }

    /* ---------------- 网络日志 ---------------- */

    static File logFile = null;

    public static void setLogFile(File f) { logFile = f; }

    static synchronized void log(String msg) {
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

    /** 瞬时断网后的重试等待：共 4 轮，累计额外等 14 秒；每轮都重新解析 DNS。 */
    static final long[] NET_RETRY_WAITS = {2000L, 4000L, 8000L};
    /** 一轮内多次失败时最多反复尝试这么久，避免手机彻底没网时让用户干等十几分钟。 */
    static final long NET_RETRY_BUDGET_MS = 90000L;

    /** 域名正常连 → 失败按 IP 直连（SNI/Host 仍是域名）→ 瞬时断网隔几秒重试。 */
    static String httpJson(String key, String url, String payload, int timeoutMs) throws Exception {
        byte[] data = payload.getBytes("utf-8");
        java.net.URL u = new java.net.URL(url);
        String hostName = u.getHost();
        String path = u.getFile();
        int readTimeout = timeoutMs > 0 ? timeoutMs : 180000;
        long started = System.currentTimeMillis();

        Exception last = null;
        int rounds = NET_RETRY_WAITS.length + 1;
        int triedRounds = 0;
        for (int round = 0; round < rounds; round++) {
            if (round > 0) {
                long spent = System.currentTimeMillis() - started;
                if (spent >= NET_RETRY_BUDGET_MS) break;
                long wait = NET_RETRY_WAITS[round - 1];
                log("网络重试 第" + (round + 1) + "轮（等待 " + wait + "ms）");
                try { Thread.sleep(wait); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
            triedRounds++;
            // 每轮重新解析：断网恢复后 DNS 可能重新可用
            String[] ips = resolve(hostName);
            java.util.List<String> targets = new java.util.ArrayList<>();
            targets.add(hostName);
            for (String ip : ips) if (!targets.contains(ip)) targets.add(ip);
            // 兜底 IP 只属于 api.minimax.cn，别的服务商不能拿去试
            if (hostName.toLowerCase().endsWith("minimax.cn")) {
                for (String ip : FALLBACK_IPS) if (!targets.contains(ip)) targets.add(ip);
            }
            if (round == 0) log("候选目标：" + targets);

            for (String target : targets) {
                long t0 = System.currentTimeMillis();
                try {
                    String r = httpOnce(key, target, hostName, path, data, readTimeout);
                    log("OK " + target + " " + u.getProtocol() + " 用时 " + (System.currentTimeMillis() - t0)
                            + "ms 请求 " + data.length + "B"
                            + (round > 0 ? "（第 " + (round + 1) + " 轮重试成功）" : ""));
                    return r;
                } catch (Exception e) {
                    long cost = System.currentTimeMillis() - t0;
                    last = e;
                    log("失败 " + target + " 第" + (round + 1) + "轮 用时 " + cost
                            + "ms " + e.getClass().getSimpleName() + " "
                            + (e.getMessage() == null ? "" : e.getMessage()));
                    // 服务端已经返回 HTTP 状态（4xx 参数/Key、5xx 网关），不是网络不通；换 IP 重发无意义
                    if (e.getMessage() != null && e.getMessage().startsWith("HTTP ")) throw e;
                    String msg = e.getMessage() == null ? "" : e.getMessage();
                    boolean isReadTimeout = e instanceof java.net.SocketTimeoutException
                            && (cost >= 60000L || msg.toLowerCase().contains("read"));
                    // 读超时/单次卡了超过 60 秒：再重试只会让用户干等十几分钟，直接给明确提示
                    if (isReadTimeout) {
                        throw new Exception("等待接口 " + hostName + " 响应超时（" + (cost / 1000)
                                + " 秒），请检查手机网络后重试");
                    }
                    if (cost >= 60000L) {
                        throw new Exception("请求接口 " + hostName + " 时连接中断（等待 " + (cost / 1000)
                                + " 秒：" + (msg.isEmpty() ? e.getClass().getSimpleName() : msg)
                                + "），请检查手机网络 / VPN 后重试");
                    }
                    // 连接超时（约 20 秒）就别在本轮把每个备用 IP 都等一遍，留到下一轮重试
                    if (cost >= 10000L) break;
                }
            }
        }

        String m = last == null ? "未知" : (last.getMessage() == null ? last.getClass().getSimpleName() : last.getMessage());
        String cls = last == null ? "" : last.getClass().getSimpleName();
        String hint;
        if (m.contains("Unable to resolve host") || m.contains("No address associated"))
            hint = "域名解析失败（手机当前可能没有网络，或 VPN 刚断开）";
        else if (m.contains("Software caused connection abort") || m.contains("Broken pipe")
                || m.contains("Connection reset") || m.contains("connection abort"))
            hint = "网络连接中途被断开";
        else if (m.contains("Network is unreachable") || m.contains("No route to host"))
            hint = "网络不可用（Wi-Fi / 移动数据没有连通）";
        else if (m.toLowerCase().contains("timed out") || m.toLowerCase().contains("timeout"))
            hint = "连接超时";
        else
            hint = cls;
        throw new Exception("连接失败：" + hostName + "\n" + hint + "（" + cls + " " + m + "）"
                + "\n已自动重试 " + Math.max(1, triedRounds) + " 轮，请检查手机网络 / VPN 后重试。");
    }

    /** 单次请求。target 为域名或 IP；IP 直连时 SNI 与 Host 头仍用 hostName。 */
    static String httpOnce(String key, String target, String hostName, String path, byte[] data, int readTimeout) throws Exception {
        boolean byIp = !target.equals(hostName);
        String spec = "https://" + target + path;
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(spec).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(TIMEOUT_CONNECT);
        c.setReadTimeout(readTimeout);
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
