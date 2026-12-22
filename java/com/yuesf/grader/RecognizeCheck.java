package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 识别结果校验：按功能清单 B 识别「识别结果校验」一条实现。
 *
 * 检查三项：
 * 1) 字段是否齐全（no / stem / box 必须在；student_answer 可为空）
 * 2) 框坐标是否越界，或与相邻框重叠超过一半
 * 3) 题号是否连续
 *
 * 不合格的题标为「定位失败」（locate_failed=true），保留题号与题干以便人工核对，
 * 但这类题不参与勾叉绘制，也会在记录里标「数据不完整」。
 */
public class RecognizeCheck {

    /** 相邻框重叠面积超过一半即判为定位失败。 */
    static final double OVERLAP_LIMIT = 0.5;
    /** 题号允许的最大间隔，超过说明识别漏题或题号错乱。 */
    static final int MAX_NO_GAP = 2;

    /** 校验结果：ok 题数、失败题号列表、以及整页是否存在致命问题。 */
    public static class Result {
        public int total = 0;
        public int ok = 0;
        public final List<Integer> failedNos = new ArrayList<>();
        public final List<String> reasons = new ArrayList<>();
        /** 整页级问题：题号不连续等，会影响整卷可信度。 */
        public final List<String> pageIssues = new ArrayList<>();

        public boolean hasIssue() {
            return !failedNos.isEmpty() || !pageIssues.isEmpty();
        }

        public String summary() {
            if (!hasIssue()) return "识别校验通过";
            StringBuilder sb = new StringBuilder();
            if (!failedNos.isEmpty())
                sb.append("定位失败 ").append(failedNos.size()).append(" 题（").append(join(failedNos)).append("）");
            if (!pageIssues.isEmpty()) {
                if (sb.length() > 0) sb.append("；");
                sb.append(join(pageIssues));
            }
            return sb.toString();
        }

        static String join(List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(list.get(i));
            }
            return sb.toString();
        }
    }

    /**
     * 就地校验：给每题补 locate_failed / locate_reason 字段，并返回统计。
     * 不修改题号与题干，保持「题目信息原样留存」。
     */
    public static Result check(JSONArray questions) {
        Result r = new Result();
        if (questions == null || questions.length() == 0) {
            r.pageIssues.add("没有识别到任何题目");
            return r;
        }
        r.total = questions.length();

        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < questions.length(); i++) {
            list.add(questions.optJSONObject(i));
        }

        // ---- 1) 字段齐全 ----
        for (int i = 0; i < list.size(); i++) {
            JSONObject q = list.get(i);
            if (q == null) {
                r.failedNos.add(-1);
                r.reasons.add("第 " + (i + 1) + " 项不是对象");
                continue;
            }
            String why = null;
            if (!q.has("no")) why = "缺题号";
            else if (!q.has("stem")) why = "缺题干";
            else {
                JSONObject b = q.optJSONObject("box");
                if (b == null) why = "缺位置框";
                else if (!b.has("x") || !b.has("y") || !b.has("w") || !b.has("h"))
                    why = "位置框字段不全";
            }
            if (why != null) {
                mark(q, why);
                r.failedNos.add(q.optInt("no", -1));
                r.reasons.add("第 " + q.optInt("no", -1) + " 题：" + why);
            }
        }

        // ---- 2) 框坐标越界 / 相邻框重叠超一半 ----
        for (int i = 0; i < list.size(); i++) {
            JSONObject q = list.get(i);
            if (q == null || q.optBoolean("locate_failed", false)) continue;
            JSONObject b = q.optJSONObject("box");
            if (b == null) continue;
            double x = b.optDouble("x", -1), y = b.optDouble("y", -1);
            double w = b.optDouble("w", -1), h = b.optDouble("h", -1);
            String why = null;
            if (w <= 0 || h <= 0) why = "位置框宽高非法";
            else if (x < -0.01 || y < -0.01 || x + w > 1.01 || y + h > 1.01)
                why = "位置框越出页面";
            if (why != null) {
                mark(q, why);
                r.failedNos.add(q.optInt("no", -1));
                r.reasons.add("第 " + q.optInt("no", -1) + " 题：" + why);
                continue;
            }
            // 与相邻框重叠
            double maxOverlap = 0;
            int overlapWith = -1;
            for (int j = 0; j < list.size(); j++) {
                if (i == j) continue;
                JSONObject q2 = list.get(j);
                if (q2 == null) continue;
                JSONObject b2 = q2.optJSONObject("box");
                if (b2 == null) continue;
                double ov = overlapRatio(b, b2);
                if (ov > maxOverlap) {
                    maxOverlap = ov;
                    overlapWith = q2.optInt("no", -1);
                }
            }
            if (maxOverlap > OVERLAP_LIMIT) {
                String w2 = "位置框与第 " + overlapWith + " 题重叠 "
                        + Math.round(maxOverlap * 100) + "%";
                mark(q, w2);
                r.failedNos.add(q.optInt("no", -1));
                r.reasons.add("第 " + q.optInt("no", -1) + " 题：" + w2);
            }
        }

        // ---- 3) 题号连续 ----
        List<Integer> nos = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            JSONObject q = list.get(i);
            if (q == null) continue;
            nos.add(q.optInt("no", -1));
        }
        Set<Integer> uniq = new HashSet<>(nos);
        if (uniq.size() != nos.size()) {
            r.pageIssues.add("题号有重复");
        }
        // 按识别顺序检查相邻题号跳变（允许间隔 1~MAX_NO_GAP）
        List<Integer> sorted = new ArrayList<>(nos);
        java.util.Collections.sort(sorted);
        for (int i = 1; i < sorted.size(); i++) {
            int gap = sorted.get(i) - sorted.get(i - 1);
            if (gap > MAX_NO_GAP) {
                r.pageIssues.add("题号不连续（第 " + sorted.get(i - 1) + " 题之后直接跳到第 "
                        + sorted.get(i) + " 题）");
                break;
            }
        }
        // 题号本身重复的，标定位失败
        for (int i = 0; i < list.size(); i++) {
            JSONObject q = list.get(i);
            if (q == null || q.optBoolean("locate_failed", false)) continue;
            int no = q.optInt("no", -1);
            int cnt = 0;
            for (Integer n : nos) if (n == no) cnt++;
            if (cnt > 1) {
                mark(q, "题号重复");
                r.failedNos.add(no);
                r.reasons.add("第 " + no + " 题：题号重复");
            }
        }

        for (int i = 0; i < list.size(); i++) {
            JSONObject q = list.get(i);
            if (q != null && !q.optBoolean("locate_failed", false)) r.ok++;
        }
        return r;
    }

    /** 两个归一化框的交集面积占较小框面积的比例。 */
    static double overlapRatio(JSONObject a, JSONObject b) {
        double ax = a.optDouble("x", 0), ay = a.optDouble("y", 0);
        double aw = a.optDouble("w", 0), ah = a.optDouble("h", 0);
        double bx = b.optDouble("x", 0), by = b.optDouble("y", 0);
        double bw = b.optDouble("w", 0), bh = b.optDouble("h", 0);
        double ix = Math.max(0, Math.min(ax + aw, bx + bw) - Math.max(ax, bx));
        double iy = Math.max(0, Math.min(ay + ah, by + bh) - Math.max(ay, by));
        double inter = ix * iy;
        if (inter <= 0) return 0;
        double areaA = aw * ah, areaB = bw * bh;
        double smaller = Math.min(areaA, areaB);
        if (smaller <= 0) return 0;
        return inter / smaller;
    }

    static void mark(JSONObject q, String why) {
        try {
            q.put("locate_failed", true);
            q.put("locate_reason", why);
        } catch (Exception ignored) { }
    }
}
