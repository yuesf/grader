package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 核心逻辑的 JVM 单元测试（不依赖 Android 框架）。
 * 覆盖：识别校验、题型分流、置信度合成、三态收敛、判分自检。
 *
 * 运行方式见 test/run-tests.sh
 */
public class CoreTest {

    static int pass = 0, fail = 0;

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name);
        }
    }

    static void eq(String name, Object got, Object want) {
        boolean ok = got == null ? want == null : got.equals(want);
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + "  want[" + want + "] got[" + got + "]");
        }
    }

    static JSONObject q(int no, double x, double y, double w, double h) throws Exception {
        JSONObject o = new JSONObject();
        o.put("no", no);
        o.put("stem", "题目" + no);
        o.put("student_answer", "1");
        JSONObject b = new JSONObject();
        b.put("x", x); b.put("y", y); b.put("w", w); b.put("h", h);
        o.put("box", b);
        return o;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 识别结果校验 ===");
        {
            // 正常：两题不重叠、题号连续
            JSONArray qs = new JSONArray();
            qs.put(q(1, 0.05, 0.05, 0.9, 0.08));
            qs.put(q(2, 0.05, 0.20, 0.9, 0.08));
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            eq("正常两题：0 题定位失败", r.failedNos.size(), 0);
            check("正常两题：无异常", !r.hasIssue());
        }
        {
            // 框重叠超一半
            JSONArray qs = new JSONArray();
            qs.put(q(1, 0.05, 0.05, 0.9, 0.08));
            qs.put(q(2, 0.05, 0.06, 0.9, 0.08));   // 与第1题重叠 ~87%
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            check("重叠超一半：判为定位失败", r.failedNos.size() >= 1);
            check("重叠超一半：题目带 locate_failed", qs.optJSONObject(1).optBoolean("locate_failed", false));
        }
        {
            // 框越界
            JSONArray qs = new JSONArray();
            qs.put(q(1, 0.95, 0.05, 0.9, 0.08));   // x+w=1.85 越界
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            check("框越界：判为定位失败", r.failedNos.size() >= 1);
        }
        {
            // 题号不连续（跳 5）
            JSONArray qs = new JSONArray();
            qs.put(q(1, 0.05, 0.05, 0.9, 0.08));
            qs.put(q(6, 0.05, 0.20, 0.9, 0.08));
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            check("题号不连续：记为页面级问题", r.pageIssues.size() >= 1);
        }
        {
            // 缺字段
            JSONArray qs = new JSONArray();
            JSONObject bad = new JSONObject();
            bad.put("no", 1);
            bad.put("stem", "缺框");
            qs.put(bad);
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            check("缺位置框：判为定位失败", r.failedNos.size() >= 1);
        }
        {
            // 题号重复
            JSONArray qs = new JSONArray();
            qs.put(q(1, 0.05, 0.05, 0.9, 0.08));
            qs.put(q(1, 0.05, 0.20, 0.9, 0.08));
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            check("题号重复：记为页面级问题", r.pageIssues.size() >= 1);
        }

        System.out.println("=== 小题级识别 ===");
        {
            // 口算区几十道小算式：每个独立小题都要有独立框，且相邻不重叠
            JSONArray qs = new JSONArray();
            for (int i = 0; i < 40; i++) {
                int col = i % 4, row = i / 4;
                qs.put(q(i + 1, 0.05 + col * 0.23, 0.05 + row * 0.045, 0.20, 0.035));
            }
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            eq("口算 40 小题全部识别", qs.length(), 40);
            eq("口算 40 小题：0 题定位失败", r.failedNos.size(), 0);
            check("口算 40 小题：题号连续无异常", !r.hasIssue());
        }
        {
            // 竖式计算：4 个竖式各一题，不能整块并成一道
            JSONArray qs = new JSONArray();
            qs.put(q(1, 0.05, 0.05, 0.20, 0.20));
            qs.put(q(2, 0.30, 0.05, 0.20, 0.20));
            qs.put(q(3, 0.55, 0.05, 0.20, 0.20));
            qs.put(q(4, 0.80, 0.05, 0.19, 0.20));
            RecognizeCheck.Result r = RecognizeCheck.check(qs);
            eq("竖式 4 题独立", qs.length(), 4);
            eq("竖式 4 题：0 题定位失败", r.failedNos.size(), 0);
        }

        System.out.println("=== 题型分流 ===");
        {
            JSONObject o = new JSONObject();
            o.put("type", "选择");
            eq("type=选择 → 选择题", Grade.typeOf(o), Grade.T_CHOICE);
            o.put("type", "填空");
            eq("type=填空 → 填空题", Grade.typeOf(o), Grade.T_BLANK);
            o.put("type", "计算");
            eq("type=计算 → 计算题", Grade.typeOf(o), Grade.T_CALC);
            o.put("type", "解答");
            eq("type=解答 → 解答题", Grade.typeOf(o), Grade.T_SOLUTION);
            o.put("type", "解答题");
            eq("type=解答题 → 解答题", Grade.typeOf(o), Grade.T_SOLUTION);
            JSONObject empty = new JSONObject();
            eq("无 type → 未知", Grade.typeOf(empty), Grade.T_UNKNOWN);
        }

        System.out.println("=== 置信度合成与三态 ===");
        {
            // 客观题 + 精确一致：置信度应该 >= 0.7
            double c = Grade.composeConfidence(1.0, Grade.CONSISTENT_EXACT, Grade.T_CHOICE);
            check("客观题精确一致：置信度达标", c >= Grade.UNSURE_THRESHOLD);
            eq("客观题精确一致：判 right", Grade.finalize("right", c), "right");
        }
        {
            // 解答题 + 模型低置信：应降为 unsure
            double c = Grade.composeConfidence(0.5, Grade.CONSISTENT_MODEL, Grade.T_SOLUTION);
            check("解答题低置信：低于阈值", c < Grade.UNSURE_THRESHOLD);
            eq("低于阈值：强制降 unsure", Grade.finalize("right", c), "unsure");
        }
        {
            eq("非 right/wrong → unsure", Grade.finalize("maybe", 0.99), "unsure");
            eq("null → unsure", Grade.finalize(null, 0.99), "unsure");
            eq("高置信 wrong 保留", Grade.finalize("wrong", 0.95), "wrong");
        }
        {
            // 题型先验：客观题应比解答题先验高
            check("客观题先验 > 解答题先验",
                    Grade.typePrior(Grade.T_CHOICE) > Grade.typePrior(Grade.T_SOLUTION));
        }

        System.out.println("=== 判分自检 ===");
        {
            JSONArray qs = new JSONArray();
            eq("空卷：无异常", Grade.selfCheck(qs, 0, 0, 0), "");
            eq("全对（3题）：提示分布异常", Grade.selfCheck(qs, 3, 0, 0).contains("全部判对"), true);
            eq("全错（3题）：提示分布异常", Grade.selfCheck(qs, 0, 3, 0).contains("全部判错"), true);
            eq("正常分布：无异常", Grade.selfCheck(qs, 2, 1, 0), "");
        }

        System.out.println("=== 题目级记录完整性 ===");
        {
            JSONObject q = new JSONObject();
            q.put("no", 1); q.put("stem", "题"); q.put("verdict", "right");
            q.put("confidence", 0.9); q.put("basis", "与标准答案一致");
            q.put("ref_answer", "4"); q.put("ref_source", "模型裁决");
            check("字段齐全：完整", Grade.complete(q));
            JSONObject q2 = new JSONObject();
            q2.put("no", 1); q2.put("stem", "题"); q2.put("verdict", "right");
            check("缺 ref_answer：不完整", !Grade.complete(q2));
            JSONObject q3 = new JSONObject();
            q3.put("no", 1); q3.put("stem", "题"); q3.put("verdict", "right");
            q3.put("confidence", 0.9); q3.put("basis", "x");
            q3.put("ref_answer", "4"); q3.put("ref_source", "模型裁决");
            q3.put("locate_failed", true);
            check("定位失败：不完整", !Grade.complete(q3));
        }

        System.out.println("=== 归一化与数值等价 ===");
        {
            eq("去空格与全角", Grade.norm("  Ａ ＋ Ｂ "), Grade.norm("A+B"));
            eq("去单位", Grade.norm("64元"), Grade.norm("64"));
            eq("大小写统一", Grade.norm("X=4"), Grade.norm("x=4"));
        }

        System.out.println("=== 本地确定性验算（消除模型漂移） ===");
        {
            // 口算：题干末尾等号 + 学生答案
            Model.LocalResult r1 = Model.localVerify("9.9-4.8=", "5.1");
            check("口算正确", r1 != null && "right".equals(r1.verdict));
            Model.LocalResult r2 = Model.localVerify("9.9-4.8=", "5.2");
            check("口算算错", r2 != null && "wrong".equals(r2.verdict));
            Model.LocalResult r3 = Model.localVerify("25×8=", "200");
            check("乘法含中文运算符", r3 != null && "right".equals(r3.verdict));
            Model.LocalResult r4 = Model.localVerify("120×60=", "7200");
            check("大数乘法", r4 != null && "right".equals(r4.verdict));
            // 带余除法：学生写 商……余
            Model.LocalResult r5 = Model.localVerify("490÷24", "20……10");
            check("带余除法正确", r5 != null && "right".equals(r5.verdict));
            Model.LocalResult r6 = Model.localVerify("490÷24", "20……11");
            check("带余除法余数错", r6 != null && "wrong".equals(r6.verdict));
            // 含□填空：把学生答案代入□，链式等式逐段验证
            Model.LocalResult r7 = Model.localVerify("(420-168)÷(□÷2)=3", "168");
            check("填数正确（含□括号）", r7 != null && "right".equals(r7.verdict));
            Model.LocalResult r8 = Model.localVerify("□×[165-(65+43)]=741", "13");
            check("填数正确（含□方括号）", r8 != null && "right".equals(r8.verdict));
            Model.LocalResult r9 = Model.localVerify("52×□-720÷48=921", "18");
            check("填数正确（混合运算）", r9 != null && "right".equals(r9.verdict));
            Model.LocalResult r10 = Model.localVerify("52×□-720÷48=921", "19");
            check("填数错误", r10 != null && "wrong".equals(r10.verdict));
            // 非算式（竖式谜题/应用题）本地算不了 → 返回 null 交模型
            check("竖式谜题交模型", Model.localVerify("在□里填上合适的数。", "1、4、4、6") == null);
            check("应用题交模型", Model.localVerify("小明有12个苹果，分给3人，每人几个？", "4") == null);
        }

        System.out.println("=== 解析步骤符号复算（错误步骤必须隐藏） ===");
        {
            // 本次 bug：验算步骤把正确算式和「≠」反例塞进同一格
            check("验算含≠反例 → 判错隐藏",
                    Boolean.FALSE.equals(Model.verify("252÷42÷2=3；252÷1.852941÷2≈68≠3", "")));
            check("多算式全对 → 通过",
                    Boolean.TRUE.equals(Model.verify("252÷42÷2=3；252÷6=42", "")));
            check("多算式其中一个算错 → 判错隐藏",
                    Boolean.FALSE.equals(Model.verify("420-168=252；25×8=201", "")));
            check("!= 否定式 → 判错隐藏",
                    Boolean.FALSE.equals(Model.verify("3+3=6；4+4!=9", "")));
            check("单个等式正确", Boolean.TRUE.equals(Model.verify("420-168=252", "")));
            check("约等号当等号", Boolean.TRUE.equals(Model.verify("252÷42÷2≈3", "")));
            check("链式等式全等", Boolean.TRUE.equals(Model.verify("32+79=111=111", "")));
            check("链式等式中间不等 → 判错", Boolean.FALSE.equals(Model.verify("32+79=112=111", "")));
            check("无等号用result比对", Boolean.TRUE.equals(Model.verify("252÷42÷2", "3")));
            check("无等号result不符 → 判错", Boolean.FALSE.equals(Model.verify("252÷42÷2", "4")));
            check("含□无法复算 → 不硬判", Model.verify("252=3×(□×2)", "") == null);
            check("空算式 → 不硬判", Model.verify("", "") == null);
        }

        System.out.println("=== 解析步骤自动纠正：指出问题而非只隐藏 ===");
        {
            JSONArray ok = new JSONArray();
            JSONObject s1 = new JSONObject();
            s1.put("desc", "先算除法"); s1.put("expr", "252÷42=6"); s1.put("result", "6");
            JSONObject s2 = new JSONObject();
            s2.put("desc", "再除以2"); s2.put("expr", "6÷2=3"); s2.put("result", "3");
            ok.put(s1); ok.put(s2);
            check("全部复算通过 → 无问题", Model.stepsIssue(ok, "3").isEmpty());

            JSONArray bad = new JSONArray();
            JSONObject b1 = new JSONObject();
            b1.put("desc", "计算"); b1.put("expr", "420-168=253"); b1.put("result", "253");
            bad.put(b1);
            String issue1 = Model.stepsIssue(bad, "252");
            check("等式算错 → 指出哪一步并给出正确值",
                    issue1.contains("第 1 步") && issue1.contains("252"));
            check("终值也不对 → 同时指出与正确答案不一致", issue1.contains("正确答案"));

            JSONArray neg = new JSONArray();
            JSONObject n1 = new JSONObject();
            n1.put("desc", "验算"); n1.put("expr", "252÷42÷2=3；252÷1.852941÷2≈68≠3"); n1.put("result", "3");
            neg.put(n1);
            check("否定式反例 → 指出「否定式」问题",
                    Model.stepsIssue(neg, "3").contains("否定式"));

            JSONArray wrongFinal = new JSONArray();
            JSONObject w1 = new JSONObject();
            w1.put("desc", "计算"); w1.put("expr", "6÷2=4"); w1.put("result", "4");
            wrongFinal.put(w1);
            check("终值与正确答案不一致 → 报出",
                    Model.stepsIssue(wrongFinal, "3").contains("与正确答案"));

            JSONArray unknown = new JSONArray();
            JSONObject u1 = new JSONObject();
            u1.put("desc", "设未知数"); u1.put("expr", "x=4"); u1.put("result", "x=4");
            unknown.put(u1);
            check("含字母无法复算 → 不误报", Model.stepsIssue(unknown, "x=4").isEmpty());

            check("空步骤 → 明确报没有步骤", Model.stepsIssue(new JSONArray(), "3").contains("没有返回"));
            check("终值按数值等价比较（x=4 与 4）",
                    Model.finalAnswerIssue(ok, "3") == null && Model.finalAnswerIssue(ok, "3.0") == null);
        }

        System.out.println();
        System.out.println("=== 本地兜底步骤（模型改不对时输出正确结果） ===");
        {
            // 口算：题干末尾等号 + 答案 → 构造完整等式
            JSONArray fb = Model.fallbackSteps("8-0.7=", "7.3");
            check("口算兜底生成步骤", fb != null && fb.length() == 1);
            check("口算兜底能通过复算校验", Model.stepsIssue(fb, "7.3").isEmpty());
            check("口算兜底等式正确", fb != null && "8-0.7=7.3".equals(fb.optJSONObject(0).optString("expr")));

            // 含□填空：把答案代回方框
            JSONArray fb2 = Model.fallbackSteps("□×[165-(65+43)]=741", "13");
            check("含□填空兜底生成步骤", fb2 != null && fb2.length() == 1);
            check("含□填空兜底能通过复算", fb2 != null && Model.stepsIssue(fb2, "13").isEmpty());

            // 带余除法：除数×商+余数=被除数
            JSONArray fb3 = Model.fallbackSteps("490÷24", "20……10");
            check("带余除法兜底生成步骤", fb3 != null && fb3.length() == 1);
            check("带余除法兜底能通过复算", fb3 != null && Model.stepsIssue(fb3, "20……10").isEmpty());

            // 处理不了的题（普通解答题）不硬造
            check("解答题不硬造兜底", Model.fallbackSteps("一个数与3的和是7，求这个数", "4") == null);
            check("空题干不兜底", Model.fallbackSteps("", "4") == null);
        }

        System.out.println();
        System.out.println("=== 本地求正确答案：含□等式解□ + 修正本地验算的 ref ===");
        {
            eq("解□：(420-168)÷□÷2=3", Model.localAnswer("(420-168)÷□÷2=3"), "42");
            eq("解□：52×□-720÷48=921", Model.localAnswer("52×□-720÷48=921"), "18");
            eq("解□：□×[165-(65+43)]=741", Model.localAnswer("□×[165-(65+43)]=741"), "13");
            eq("解□：链式等式 □×8=32+79=111", Model.localAnswer("□×8=32+79=111"), "13.875");
            eq("解□：□÷2+3=5", Model.localAnswer("□÷2+3=5"), "4");
            eq("解□：3×(□+1)=12", Model.localAnswer("3×(□+1)=12"), "3");
            check("□8 这类数位填空不硬解", Model.localAnswer("□8÷32+79=111") == null);
            check("多个□不硬解", Model.localAnswer("□+□=10") == null);
            eq("口算直接算结果", Model.localAnswer("8-0.7="), "7.3");
            check("应用题不求答案", Model.localAnswer("小明有12个苹果，分给3人，每人几个？") == null);

            // 含□答错时，ref 必须是正确的□值，而不是把学生错误答案代进去算出来的等式值
            Model.LocalResult w1 = Model.localVerify("(420-168)÷□÷2=3", "68");
            check("含□答错 → 判错", w1 != null && "wrong".equals(w1.verdict));
            eq("含□答错的 ref 是正确答案 42（不是 1.852941）", w1 == null ? null : w1.ref, "42");
            Model.LocalResult w2 = Model.localVerify("52×□-720÷48=921", "78");
            eq("含□答错的 ref 是 18（不是 4041）", w2 == null ? null : w2.ref, "18");
            Model.LocalResult r1 = Model.localVerify("□×[165-(65+43)]=741", "13");
            eq("含□答对的 ref 是 13（不是 741）", r1 == null ? null : r1.ref, "13");
            check("含□答对 → right", r1 != null && "right".equals(r1.verdict));

        }

        System.out.println();
        System.out.println("=== 分带切分与去重合并 ===");
        {
            // 有空白段时，刀口要落在空白行里（不能把一道题劈成两半）
            int[] ink = new int[120];
            for (int i = 0; i < 30; i++) ink[i] = 5;
            for (int i = 45; i < 80; i++) ink[i] = 5;
            int[] cuts = Bands.cutRows(ink, 3);
            check("空白处下刀：切出 1 个刀口", cuts.length == 1);
            check("刀口落在空白段内", cuts.length == 1 && cuts[0] > 30 && cuts[0] < 45);
        }
        {
            // 没有空白可切 → 等分
            int[] ink = new int[120];
            for (int i = 0; i < 120; i++) ink[i] = 5;
            int[] cuts = Bands.cutRows(ink, 3);
            check("无空白时退回等分", cuts.length == 2 && cuts[0] == 40 && cuts[1] == 80);
        }
        {
            check("只切一条时没有刀口", Bands.cutRows(new int[]{1, 1, 1}, 1).length == 0);
        }
        {
            // 框重叠 → 同一道题，只能留一条
            java.util.List<JSONObject> items = new java.util.ArrayList<>();
            items.add(item("5.1", 0.10, 0.10, 0.10, 0.05));
            items.add(item("5.1", 0.105, 0.102, 0.10, 0.05));
            JSONArray m = Bands.merge(items);
            check("框重叠的判为同一道题", m.length() == 1);
        }
        {
            // 答案相同但位置差得远 → 两道题
            java.util.List<JSONObject> items = new java.util.ArrayList<>();
            items.add(item("5.1", 0.10, 0.10, 0.10, 0.05));
            items.add(item("5.1", 0.60, 0.60, 0.10, 0.05));
            JSONArray m = Bands.merge(items);
            check("同答案远距离算两道题", m.length() == 2);
        }
        {
            // 答案相同、位置贴近但框没重叠 → 仍算同一道题
            java.util.List<JSONObject> items = new java.util.ArrayList<>();
            items.add(item("7", 0.10, 0.10, 0.10, 0.05));
            items.add(item("7", 0.12, 0.115, 0.09, 0.05));
            JSONArray m = Bands.merge(items);
            check("同答案贴近判为同一道题", m.length() == 1);
        }
        {
            // 阅读顺序：从上到下、同行从左到右，并重新编号
            java.util.List<JSONObject> items = new java.util.ArrayList<>();
            items.add(item("c", 0.60, 0.30, 0.10, 0.05));
            items.add(item("a", 0.10, 0.10, 0.10, 0.05));
            items.add(item("b", 0.40, 0.10, 0.10, 0.05));
            JSONArray m = Bands.merge(items);
            check("合并后按阅读顺序重排并重编号",
                    m.length() == 3
                            && "a".equals(m.optJSONObject(0).optString("student_answer"))
                            && "b".equals(m.optJSONObject(1).optString("student_answer"))
                            && "c".equals(m.optJSONObject(2).optString("student_answer"))
                            && m.optJSONObject(0).optInt("no") == 1
                            && m.optJSONObject(2).optInt("no") == 3);
        }
        {
            // 相邻条重复出现的同一道题，合并后只留一条（老逻辑在这里会误删大量题）
            java.util.List<JSONObject> items = new java.util.ArrayList<>();
            items.add(item("32", 0.12, 0.202, 0.10, 0.026));
            items.add(item("32", 0.125, 0.205, 0.10, 0.026));
            items.add(item("59", 0.30, 0.30, 0.10, 0.026));
            check("相邻条重复题合并成一条", Bands.merge(items).length() == 2);
        }

        System.out.println();
        System.out.println("=== 端侧模型通道：MCP 返回解析 ===");
        {
            JSONArray a = DeviceModel.extractQuestions(
                    "好的，这是结果：\n```json\n{\"questions\":[{\"no\":1,\"stem\":\"1+1\",\"student_answer\":\"2\"}]}\n```\n还有别的吗");
            check("端侧返回带代码块也能抠出题目",
                    a != null && a.length() == 1 && "2".equals(a.optJSONObject(0).optString("student_answer")));

            JSONArray b = DeviceModel.extractQuestions("{\"questions\":[{\"no\":1},{\"no\":2}]}");
            check("端侧返回纯 JSON 直接解析", b != null && b.length() == 2);

            JSONArray c = DeviceModel.extractQuestions("[{\"no\":1},{\"no\":2},{\"no\":3}]");
            check("端侧返回数组也能解析", c != null && c.length() == 3);

            check("端侧返回非 JSON 不硬编数据", DeviceModel.extractQuestions("我看不清这张图") == null);
            check("端侧返回空内容不硬编数据", DeviceModel.extractQuestions("") == null);
        }

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) System.exit(1);
    }

    /** 造一条只带作答和框的题目（去重测试用）。 */
    static JSONObject item(String ans, double x, double y, double w, double h) throws Exception {
        JSONObject o = new JSONObject();
        o.put("student_answer", ans);
        JSONObject b = new JSONObject();
        b.put("x", x); b.put("y", y); b.put("w", w); b.put("h", h);
        o.put("box", b);
        return o;
    }
}
