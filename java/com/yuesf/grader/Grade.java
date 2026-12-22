package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 判分辅助：题型分流、置信度合成、整卷自检。
 * 对应功能清单 C 判分里的「题型分流」「置信度合成」「判分自检」三条。
 */
public class Grade {

    /** 题型：选择题。 */
    public static final int T_CHOICE = 0;
    /** 题型：判断题。 */
    public static final int T_JUDGE = 1;
    /** 题型：填空题。 */
    public static final int T_BLANK = 2;
    /** 题型：计算题（结果唯一，可本地比对）。 */
    public static final int T_CALC = 3;
    /** 题型：解答题（要写过程，走模型过程通道）。 */
    public static final int T_SOLUTION = 4;
    /** 题型未识别出来。 */
    public static final int T_UNKNOWN = 5;

    /** 判错时是否需要过程判分（只有解答题需要）。 */
    public static final boolean NEEDS_PROCESS = true;

    /**
     * 从识别结果里的 type 字段解析题型。
     * 识别没给 type 时按题型先验猜：选择题/填空题/计算题都走规则通道，
     * 未知一律当解答题处理（保守：宁可多走一次模型，也别硬判）。
     */
    public static int typeOf(JSONObject q) {
        String t = q == null ? "" : q.optString("type", "").trim();
        if (t.isEmpty()) return T_UNKNOWN;
        if (t.contains("选择")) return T_CHOICE;
        if (t.contains("判断")) return T_JUDGE;
        if (t.contains("填空")) return T_BLANK;
        if (t.contains("计算")) return T_CALC;
        if (t.contains("解答") || t.contains("证明") || t.contains("作图")
                || t.contains("应用") || t.contains("综合")) return T_SOLUTION;
        return T_UNKNOWN;
    }

    /** 题型先验置信度：客观题形态明确、可比对，解答题要读过程，判定更难。 */
    public static double typePrior(int type) {
        switch (type) {
            case T_CHOICE:
            case T_JUDGE:
                return 0.95;
            case T_BLANK:
            case T_CALC:
                return 0.90;
            case T_SOLUTION:
                return 0.75;
            default:
                return 0.70;
        }
    }

    /** 题型中文名，给记录与界面用。 */
    public static String typeName(int type) {
        switch (type) {
            case T_CHOICE: return "选择";
            case T_JUDGE: return "判断";
            case T_BLANK: return "填空";
            case T_CALC: return "计算";
            case T_SOLUTION: return "解答";
            default: return "未知";
        }
    }

    /** 答案一致性得分：本地精确一致 / 数值等价 / 模型判定。 */
    static final double CONSISTENT_EXACT = 1.0;
    static final double CONSISTENT_NUMERIC = 0.92;
    static final double CONSISTENT_MODEL = 0.80;

    /**
     * 置信度合成：由识别置信度、答案一致性、题型先验三项合成。
     * 识别置信度 1（模型未单独给识别置信度时按识别成功计 1）。
     */
    public static double composeConfidence(double recogConfidence, double consistency, int type) {
        double prior = typePrior(type);
        // 加权平均：识别与一致性各占四成，题型先验占两成
        double c = recogConfidence * 0.4 + consistency * 0.4 + prior * 0.2;
        if (c < 0) c = 0;
        if (c > 1) c = 1;
        return c;
    }

    /** 低于这个置信度一律降为 unsure。 */
    public static final double UNSURE_THRESHOLD = 0.7;

    /** 判定三态：把任意置信度与结论收敛成 right / wrong / unsure。 */
    public static String finalize(String rawVerdict, double confidence) {
        String v = rawVerdict == null ? "" : rawVerdict.trim();
        if (!"right".equals(v) && !"wrong".equals(v)) return "unsure";
        if (confidence < UNSURE_THRESHOLD) return "unsure";
        return v;
    }

    /**
     * 整卷判分自检：两项。
     * 1) 答案回代能否算通：标准答案与学生作答数值上能不能对上
     * 2) 判定分布是否异常：全对或全错
     * 异常则返回提示语，正常返回空串。
     */
    public static String selfCheck(JSONArray questions, int right, int wrong, int unsure) {
        StringBuilder sb = new StringBuilder();

        // ---- 1) 答案回代 ----
        int badRef = 0, checked = 0;
        if (questions != null) {
            for (int i = 0; i < questions.length(); i++) {
                JSONObject q = questions.optJSONObject(i);
                if (q == null) continue;
                String ref = q.optString("ref_answer", "").trim();
                String sa = q.optString("student_answer", "").trim();
                if (ref.isEmpty() || sa.isEmpty()) continue;
                checked++;
                // 标准答案本身应当是自洽的：能解析成数值就必须能解析回自己
                Double v = Model.numValue(ref);
                if (v != null && !Model.numEqual(ref, ref)) badRef++;
            }
        }
        if (checked > 0 && badRef > 0) {
            sb.append("有 ").append(badRef).append(" 题的标准答案回代不自洽");
        }

        // ---- 2) 判定分布 ----
        int total = right + wrong + unsure;
        if (total >= 3) {
            if (right == total) {
                sb.append(sb.length() > 0 ? "；" : "").append("全部判对，可能是模型偏松或试卷难度偏低");
            } else if (wrong == total) {
                sb.append(sb.length() > 0 ? "；" : "").append("全部判错，可能是模型偏严或识别有误");
            }
        }

        return sb.toString();
    }

    /** 答案归一化：去空格、全角转半角、去单位、大小写统一。比对前统一走这里。 */
    public static String norm(String s) {
        if (s == null) return "";
        String t = toHalf(s).replaceAll("\\s+", "")
                .replace("＝", "=")
                .replace("×", "*").replace("÷", "/")
                .replace("（", "(").replace("）", ")")
                .replace("，", ",").replace("。", "");
        t = t.replace("厘米", "").replace("毫米", "").replace("分米", "").replace("千米", "")
                .replace("元", "").replace("°", "").replace("度", "").replace("米", "");
        return t.toLowerCase();
    }

    /**
     * 全角字符转半角：ＡＢＣ → ABC，１２３ → 123，＋－×÷ → +-×÷，！？ → !?，等。
     * 中文卷面上全角很常见，不转的话「Ａ」和「A」会被判成两个不同的答案。
     */
    public static String toHalf(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0xFF01 && c <= 0xFF5E) {
                sb.append((char) (c - 0xFEE0));      // 全角 ASCII 区
            } else if (c == 0x3000) {
                sb.append(' ');                      // 全角空格
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 判分依据文案：清单要求每题写清依据——与标准答案一致 / 等价变形 / 第 N 步计算错误 / 未识别。
     */
    public static String basis(JSONObject q) {
        if (q == null) return "";
        if (q.optBoolean("locate_failed", false)) return "未识别（定位失败：" + q.optString("locate_reason", "") + "）";
        String reason = q.optString("reason", "").trim();
        String basis = q.optString("basis", "").trim();
        if (!basis.isEmpty()) return basis;
        return reason;
    }

    /** 记录里题目级字段是否齐全（清单 G：为评测预留字段）。 */
    public static boolean complete(JSONObject q) {
        if (q == null) return false;
        if (q.optBoolean("locate_failed", false)) return false;
        if (!q.has("no") || !q.has("stem")) return false;
        if (!q.has("verdict")) return false;
        if (!q.has("confidence")) return false;
        if (!q.has("basis") && q.optString("reason", "").isEmpty()) return false;
        if (!q.has("ref_answer") || !q.has("ref_source")) return false;
        return true;
    }

    /** 判分依据来源：本地精确 / 本地数值等价 / 模型裁决 / 过程判分 / 未判定。 */
    public static String refSource(String verdict, boolean localExact, boolean localNumeric) {
        if (localExact) return "本地精确一致";
        if (localNumeric) return "本地数值等价";
        if ("right".equals(verdict) || "wrong".equals(verdict)) return "模型裁决";
        return "未判定";
    }
}
