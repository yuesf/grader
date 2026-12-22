package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 分带识别的纯逻辑：切带位置、去重合并、阅读顺序排序。
 * 不依赖 Android 图形 API，可以在 JVM 单测里直接跑。
 *
 * 为什么要有这个类：
 * 一张口算卷有几十道小题，整页一次识别输出太长会超时，必须切成几条并行识别。
 * 但老逻辑用「题目中心必须落在本条的核心区」来过滤相邻条的重叠，
 * 模型给的坐标本来就不准，这一刀下去实测把 57 条只剩 19 条（漏掉三分之二的题）。
 * 现在改成按框重叠去重：同一批数据能留下 47 条，和整页识别的 46 题基本吻合。
 */
public class Bands {

    /** 判为同一道题的重叠度阈值。 */
    static final double IOU_DUP = 0.30;
    /** 答案文字相同、纵向距离小于此值（整页归一化）也判为同一道题。 */
    static final double SAME_TEXT_DY = 0.05;
    /** 答案文字相同时允许的横向距离。 */
    static final double SAME_TEXT_DX = 0.15;
    /** 一条带里「有墨水的行数」占比超过这个值，才认为这一条本来应该有题。 */
    static final double INK_RATIO_NEED = 0.08;

    /** 两条带之间至少留这么高（占整页比例），避免切出碎片条。 */
    private static final double MIN_BAND_GAP = 1.0 / 12.0;

    /** JSONArray → List&lt;JSONObject&gt;，方便丢给 merge。 */
    static List<JSONObject> toList(JSONArray arr) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }

    /**
     * 按每行的墨水量求出切带位置，返回条数-1 个刀口行号。
     * 优先在空白行处下刀（试卷分区间本来就有空隙），没有空白可切时退回等分。
     */
    static int[] cutRows(int[] rowInk, int maxBands) {
        int h = rowInk.length;
        if (maxBands <= 1 || h <= 0) return new int[0];

        // 找空白行段（只认夹在两段内容之间的空白：页眉页尾的大片留白切了也没意义）
        List<int[]> gaps = new ArrayList<int[]>();
        int y = 0;
        int lastInk = -1;
        for (int i = 0; i < h; i++) if (rowInk[i] > 0) lastInk = i;
        while (y < h) {
            if (rowInk[y] <= 0) {
                int s = y;
                while (y < h && rowInk[y] <= 0) y++;
                if (y - s >= Math.max(2, h / 120) && s > 0 && y <= lastInk) {
                    gaps.add(new int[]{s, y - 1});
                }
            } else {
                y++;
            }
        }
        if (gaps.isEmpty()) return equalCuts(h, maxBands);

        // 取最大的几个空白段中点当刀口
        Collections.sort(gaps, new Comparator<int[]>() {
            public int compare(int[] a, int[] b) {
                return (b[1] - b[0]) - (a[1] - a[0]);
            }
        });
        List<Integer> picked = new ArrayList<Integer>();
        int minGap = Math.max(8, (int) (h * MIN_BAND_GAP));
        for (int i = 0; i < gaps.size() && picked.size() < maxBands - 1; i++) {
            int[] g = gaps.get(i);
            int c = (g[0] + g[1]) / 2;
            boolean ok = true;
            for (int j = 0; j < picked.size(); j++) {
                if (Math.abs(picked.get(j).intValue() - c) < minGap) { ok = false; break; }
            }
            if (ok) picked.add(Integer.valueOf(c));
        }
        if (picked.isEmpty()) return equalCuts(h, maxBands);
        int[] cuts = new int[picked.size()];
        for (int i = 0; i < cuts.length; i++) cuts[i] = picked.get(i).intValue();
        Arrays.sort(cuts);
        return cuts;
    }

    /** 等分切带（没有空白可切时的退路）。 */
    static int[] equalCuts(int h, int maxBands) {
        int n = Math.max(0, maxBands - 1);
        int[] c = new int[n];
        for (int i = 0; i < n; i++) c[i] = (i + 1) * h / Math.max(1, maxBands);
        return c;
    }

    /**
     * 合并各条带的识别结果：去重 → 按阅读顺序排序 → 重新编号。
     * items 里每道题都要有整页归一化的 box。
     */
    static JSONArray merge(List<JSONObject> items) {
        List<JSONObject> keep = new ArrayList<JSONObject>();
        for (int i = 0; i < items.size(); i++) {
            JSONObject it = items.get(i);
            if (it == null) continue;
            if (isDuplicate(keep, it)) continue;
            keep.add(it);
        }
        Collections.sort(keep, READING_ORDER);
        JSONArray out = new JSONArray();
        for (int i = 0; i < keep.size(); i++) {
            try {
                keep.get(i).put("no", i + 1);
            } catch (Exception ignored) {
            }
            out.put(keep.get(i));
        }
        return out;
    }

    /** 是否和已保留的某道题是同一道（框重叠，或答案相同且位置贴近）。 */
    static boolean isDuplicate(List<JSONObject> keep, JSONObject it) {
        String t = textOf(it);
        for (int i = 0; i < keep.size(); i++) {
            JSONObject k = keep.get(i);
            if (iou(it, k) > IOU_DUP) return true;
            String kt = textOf(k);
            if (t.length() > 0 && t.equals(kt)) {
                double dy = Math.abs(centerY(it) - centerY(k));
                double dx = Math.abs(centerX(it) - centerX(k));
                if (dy < SAME_TEXT_DY && dx < SAME_TEXT_DX) return true;
            }
        }
        return false;
    }

    /** 去重用的文本：优先题干，其次学生作答。 */
    static String textOf(JSONObject q) {
        if (q == null) return "";
        String s = q.optString("stem", "").trim();
        if (s.isEmpty()) s = q.optString("student_answer", "").trim();
        return s;
    }

    /** 两个框的交并比。 */
    static double iou(JSONObject a, JSONObject b) {
        JSONObject ba = a.optJSONObject("box"), bb = b.optJSONObject("box");
        if (ba == null || bb == null) return 0;
        double ax1 = ba.optDouble("x", 0), ay1 = ba.optDouble("y", 0);
        double ax2 = ax1 + ba.optDouble("w", 0), ay2 = ay1 + ba.optDouble("h", 0);
        double bx1 = bb.optDouble("x", 0), by1 = bb.optDouble("y", 0);
        double bx2 = bx1 + bb.optDouble("w", 0), by2 = by1 + bb.optDouble("h", 0);
        double ix = Math.max(0, Math.min(ax2, bx2) - Math.max(ax1, bx1));
        double iy = Math.max(0, Math.min(ay2, by2) - Math.max(ay1, by1));
        double inter = ix * iy;
        double ua = ba.optDouble("w", 0) * ba.optDouble("h", 0)
                + bb.optDouble("w", 0) * bb.optDouble("h", 0) - inter;
        return ua > 0 ? inter / ua : 0;
    }

    static double centerX(JSONObject q) {
        JSONObject b = q.optJSONObject("box");
        if (b == null) return 0;
        return b.optDouble("x", 0) + b.optDouble("w", 0) / 2;
    }

    static double centerY(JSONObject q) {
        JSONObject b = q.optJSONObject("box");
        if (b == null) return 0;
        return b.optDouble("y", 0) + b.optDouble("h", 0) / 2;
    }

    /** 阅读顺序：先按行（y 量化到 2.5% 一行），同行从左到右。 */
    private static final Comparator<JSONObject> READING_ORDER = new Comparator<JSONObject>() {
        public int compare(JSONObject a, JSONObject b) {
            long ra = Math.round(centerY(a) / 0.025), rb = Math.round(centerY(b) / 0.025);
            if (ra != rb) return Long.compare(ra, rb);
            return Double.compare(centerX(a), centerX(b));
        }
    };
}
