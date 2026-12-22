package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * 批改主逻辑。
 *
 * 从 MainActivity 里搬出来，独立于 Activity 生命周期：
 * 之前批改跑在 Activity 的裸线程上，用户一退出 App，Activity 被销毁，
 * 线程跟着死，批改就断在半路；回到 App 什么也看不到。
 *
 * 现在由 GradeService（前台服务）调用，Activity 只负责读状态文件显示进度。
 */
public class Grader {

    /** 状态变化的回调，供界面刷新用。 */
    public interface Listener {
        void onStage(String stage);

        void onFinished(JSONObject record, String error);
    }

    /** 跑一次批改。img 为压缩后的原图副本；uri 为原始来源（可能已失效）。 */
    public static void run(GradeService svc, String imgPath, String uri, String jobId) {
        new Grader(svc).go(imgPath, uri, jobId);
    }

    private final GradeService svc;
    private Store db;
    private GradeJob job;
    private Listener listener;

    public Grader(GradeService svc) {
        this.svc = svc;
    }

    /** 挂一个进度监听（一般是 Activity）。 */
    public void setListener(Listener l) {
        this.listener = l;
    }

    void stage(String s) {
        if (job != null) {
            job.stage = s;
            job.stageStart = System.currentTimeMillis();
            job.save(db);
        }
        GradeService.updateStage(s);
        Listener l = listener;
        if (l != null) l.onStage(s);
    }

    void go(String imgPath, String uri, String jobId) {
        String err = null;
        JSONObject rec = null;
        String stage = "读取图片";
        long tStart = System.currentTimeMillis();
        long tRecog = 0, tSolve = 0, tJudge = 0;
        long kRecog = 0, kSolve = 0, kJudge = 0;
        Model.resetUsage();

        db = new Store(svc);
        job = new GradeJob(db);
        job.id = jobId == null || jobId.isEmpty() ? ("r" + System.currentTimeMillis()) : jobId;
        job.imgPath = imgPath == null ? "" : imgPath;
        job.uri = uri == null ? "" : uri;
        job.startedAt = tStart;
        job.state = "running";
        job.error = "";
        job.stage = "正在读取图片…";
        job.stageStart = tStart;
        // 复用上一轮已识别结果（重试同一张时不重复上传识别）
        GradeJob prev = GradeJob.load(db);
        if (prev != null && prev.recogJson != null && !prev.recogJson.isEmpty()
                && prev.recogKey != null && prev.recogKey.equals(job.uri + "|" + db.modelVision())) {
            job.recogJson = prev.recogJson;
            job.recogKey = prev.recogKey;
        }
        job.save(db);

        // 先查整卷结果缓存：同一张图 + 同一组模型 + 同一提示词，直接复用上次判定。
        // MiniMax temperature 固定为 1，识别/求解每次都会漂移，缓存是「三次结果一致」的兜底。
        boolean fromCache = false;
        String cacheKey = null;
        JSONArray cachedFinal = null;
        try {
            File ci = job.imgFile();
            if (ci != null && ci.exists()) {
                ResultCache rc = new ResultCache(db);
                cacheKey = rc.key(ci, db.modelVision(), db.modelText(), Model.PROMPT_VERSION);
                if (cacheKey != null) cachedFinal = rc.load(cacheKey);
            }
        } catch (Exception ignored) { }

        if (cachedFinal != null && cachedFinal.length() > 0) {
            fromCache = true;
            stage("命中缓存，直接复用这张卷子上次的批改结果");
            int cr = 0, cw = 0, cu = 0;
            for (int i = 0; i < cachedFinal.length(); i++) {
                JSONObject q = cachedFinal.optJSONObject(i);
                if (q == null) continue;
                String v = q.optString("verdict");
                if ("right".equals(v)) cr++;
                else if ("wrong".equals(v)) cw++;
                else cu++;
            }
            rec = new JSONObject();
            try {
                rec.put("id", "r" + System.currentTimeMillis());
                rec.put("ts", System.currentTimeMillis());
                JSONArray imgs = new JSONArray();
                imgs.put(job.imgPath);
                rec.put("imgs", imgs);
                rec.put("pages", 1);
                rec.put("total", cachedFinal.length());
                rec.put("right", cr);
                rec.put("wrong", cw);
                rec.put("unsure", cu);
                rec.put("score", cachedFinal.length() == 0 ? 0 : Math.round(cr * 100f / cachedFinal.length()));
                rec.put("questions", cachedFinal);
                rec.put("model_vision", db.modelVision());
                rec.put("model_text", db.modelText());
                rec.put("grade_mode", db.gradeMode());
                rec.put("prompt_version", Model.PROMPT_VERSION);
                rec.put("from_cache", true);
                rec.put("self_check", "");
                rec.put("recognize_check", "");
                rec.put("locate_failed", 0);
            } catch (Exception pe) { err = "复用缓存失败：" + msg(pe); rec = null; }
            Model.log("命中整卷缓存 key=" + cacheKey);
        } else {
        try {
            File img = job.imgFile();
            if (img == null || !img.exists()) {
                throw new Exception("原图丢失（应用私有目录里的图片不见了），请重新拍一张");
            }
            JSONArray qs = new JSONArray();
            int right = 0, wrong = 0, unsure = 0;
            String chkSummary = "";
            int chkFailed = 0;
            if (db.ultraMode()) {
                // ===== 极速模式：读图 + 求解 + 判分一次视觉调用完成，目标 3~5 秒 =====
                stage = "极速批改";
                stage("极速批改：读图、求解、判分一次完成…");
                long g0 = System.currentTimeMillis();
                JSONArray fastQs = Model.gradeFast(db, img, Model.ULTRA_BANDS);
                tRecog = System.currentTimeMillis() - g0;
                kRecog = Model.usageIn() + Model.usageOut();
                if (fastQs.length() == 0)
                    throw new Exception("模型没有识别出任何题目（可能没拍清或返回被截断）");
                for (int i = 0; i < fastQs.length(); i++) {
                    JSONObject s = fastQs.optJSONObject(i);
                    if (s == null) continue;
                    JSONObject q = buildFastQuestion(s);
                    String v = q.optString("verdict");
                    if ("right".equals(v)) right++;
                    else if ("wrong".equals(v)) wrong++;
                    else unsure++;
                    qs.put(q);
                }
            } else {
            stage("照片已读取，正在上传识别题目…");

            stage = "识别题目";
            long in0 = Model.usageIn(), out0 = Model.usageOut();
            long r0 = System.currentTimeMillis();
            JSONArray recog = null;
            String ck = job.uri + "|" + db.modelVision();
            JSONArray cached = job.getRecog();
            boolean reused = cached != null && ck.equals(job.recogKey);
            if (reused) {
                recog = cached;
            } else {
                recog = Model.recognize(db, img);
                if (recog != null && recog.length() > 0) {
                    job.setRecog(recog, ck);
                    job.save(db);
                }
            }
            tRecog = System.currentTimeMillis() - r0;
            kRecog = (Model.usageIn() - in0) + (Model.usageOut() - out0);
            if (recog == null || recog.length() == 0)
                throw new Exception("模型返回的 JSON 里没有 questions（可能没看清图片或输出被截断）");

            // 识别结果校验：字段齐全、框不越界不重叠、题号连续；不合格标「定位失败」
            RecognizeCheck.Result chk = RecognizeCheck.check(recog);
            if (chk.hasIssue()) {
                Model.log("识别校验：" + chk.summary());
            }
            chkSummary = chk.summary();
            chkFailed = chk.failedNos.size();

            stage("已识别 " + recog.length() + " 道题" + (reused ? "（复用上次识别）" : "")
                    + "，正在独立求解标准答案…");

            Map<Integer, String> refs = new HashMap<>();
            Map<Integer, JSONObject> preJudged = new HashMap<>();
            in0 = Model.usageIn();
            out0 = Model.usageOut();
            long s0 = System.currentTimeMillis();
            if (db.fastMode()) {
                // 快速模式：求解 + 判分合并成一次请求（空白作答不送，省 token）
                stage = "快速求解判分";
                JSONArray ask = new JSONArray();
                for (int i = 0; i < recog.length(); i++) {
                    JSONObject s = recog.optJSONObject(i);
                    if (s == null) continue;
                    String sa = s.optString("student_answer", "").trim();
                    if (sa.isEmpty() || "null".equalsIgnoreCase(sa)) continue;
                    JSONObject req = new JSONObject();
                    req.put("no", s.optInt("no"));
                    req.put("stem", s.optString("stem"));
                    req.put("student", sa);
                    ask.put(req);
                }
                if (ask.length() > 0) {
                    tSolve = 0;
                    stage("快速模式：一次请求同时求解并判分（" + ask.length() + " 题）…");
                    JSONObject merged = Model.solveAndJudge(db, ask);
                    tSolve = System.currentTimeMillis() - s0;
                    kSolve = (Model.usageIn() - in0) + (Model.usageOut() - out0);
                    for (int i = 0; i < ask.length(); i++) {
                        JSONObject req = ask.optJSONObject(i);
                        if (req == null) continue;
                        JSONObject r = merged.optJSONObject(String.valueOf(req.optInt("no")));
                        if (r == null) continue;
                        refs.put(req.optInt("no"), r.optString("answer", ""));
                        preJudged.put(req.optInt("no"), r);
                    }
                }
            } else {
                // 标准模式：独立求解（不看学生答案），再本地比对，答案不一致的题才批量裁决
                stage = "独立求解";
                JSONArray solved = Model.solve(db, recog, "medium");
                tSolve = System.currentTimeMillis() - s0;
                kSolve = (Model.usageIn() - in0) + (Model.usageOut() - out0);
                for (int i = 0; i < solved.length(); i++) {
                    JSONObject a = solved.optJSONObject(i);
                    if (a != null) refs.put(a.optInt("no"), a.optString("answer"));
                }
            }

            // 第一步：本地比对，能不用模型的就不用
            java.util.List<JSONObject> pending = new java.util.ArrayList<>();
            JSONArray judgeReq = new JSONArray();
            // 解答题（题型=解答）需要过程判分，单独收一批
            java.util.List<JSONObject> processPending = new java.util.ArrayList<>();
            for (int i = 0; i < recog.length(); i++) {
                JSONObject s = recog.optJSONObject(i);
                if (s == null) continue;
                String ref = refs.containsKey(s.optInt("no")) ? refs.get(s.optInt("no")) : "";
                String sa = s.optString("student_answer", "");
                int type = Grade.typeOf(s);

                JSONObject q = new JSONObject();
                q.put("no", s.optInt("no"));
                q.put("stem", s.optString("stem"));
                q.put("student_answer", sa);
                q.put("ref_answer", ref);
                q.put("box", s.optJSONObject("box"));
                q.put("answer_box", s.optJSONObject("answer_box"));
                q.put("type", Grade.typeName(type));
                q.put("type_code", type);
                // 定位失败的题保留，但不当成判分依据
                if (s.optBoolean("locate_failed", false)) {
                    q.put("locate_failed", true);
                    q.put("locate_reason", s.optString("locate_reason", ""));
                }
                // 题型分流：解答题走过程通道，客观/填空/计算走规则通道
                boolean isSolution = type == Grade.T_SOLUTION;

                String saTrim = sa.trim();
                if (saTrim.isEmpty() || "null".equalsIgnoreCase(saTrim)) {
                    // 空白作答不送模型：没写就是没写，图上明确标「未作答」，不混进待确认
                    q.put("verdict", "unsure");
                    q.put("confidence", 0.3);
                    q.put("unanswered", true);
                    q.put("error_type", "");
                    q.put("reason", "未作答（图中未见学生写的答案）");
                    q.put("basis", "未作答");
                    q.put("ref_source", ref.isEmpty() ? "未判定" : "模型独立求解");
                    unsure++;
                    qs.put(q);
                    continue;
                }
                // 本地确定性验算优先：口算/竖式/填空代入算式逐段验证，不依赖模型，
                // 结果不随 temperature 漂移。只有本地算不了的题才走模型比对。
                Model.LocalResult lr = Model.localVerify(s.optString("stem"), sa);
                if (lr != null) {
                    String lv = lr.verdict;
                    q.put("verdict", lv);
                    q.put("confidence", 1.0);
                    q.put("error_type", "right".equals(lv) ? "" : "计算失误");
                    q.put("reason", lr.reason);
                    q.put("basis", lr.reason);
                    q.put("ref_answer", lr.ref);
                    q.put("ref_source", "本地验算");
                    q.put("local_verify", true);
                    if ("right".equals(lv)) right++; else wrong++;
                    qs.put(q);
                    continue;
                }

                if (ref == null || ref.trim().isEmpty()) {
                    // 标准答案没解出来但学生有作答：强制二分类，不能让最后一题变成灰色「未批改」
                    try {
                        JSONObject fj = Model.judgeForce(db, q);
                        String fv = fj.optString("verdict", "");
                        if (!"right".equals(fv) && !"wrong".equals(fv)) fv = "wrong";
                        q.put("verdict", fv);
                        q.put("confidence", 0.85);
                        q.put("error_type", "wrong".equals(fv) ? "计算失误" : "");
                        q.put("reason", fj.optString("reason", "模型独立求解后判定"));
                        q.put("basis", fj.optString("reason", "模型独立求解后判定"));
                        q.put("ref_answer", fj.optString("answer", ""));
                        q.put("ref_source", "模型兜底判定");
                        if ("right".equals(fv)) right++; else wrong++;
                    } catch (Throwable fe) {
                        // 兜底也失败才降级为待确认，并记录原因
                        q.put("verdict", "unsure");
                        q.put("confidence", 0.3);
                        q.put("error_type", "");
                        q.put("reason", "求解与兜底判定均失败：" + msg(fe));
                        q.put("basis", "判定失败");
                        q.put("ref_source", "未判定");
                        unsure++;
                    }
                    qs.put(q);
                    continue;
                }
                boolean sameText = norm(sa).equals(norm(ref));
                boolean sameNum = !sameText && Model.numEqual(sa, ref);
                if (sameText || sameNum) {
                    // 规则通道：归一化后一致（或数值等价）直接判对
                    double consist = sameText ? Grade.CONSISTENT_EXACT : Grade.CONSISTENT_NUMERIC;
                    double conf = Grade.composeConfidence(1.0, consist, type);
                    q.put("verdict", Grade.finalize("right", conf));
                    q.put("confidence", conf);
                    q.put("error_type", "");
                    q.put("reason", sameText ? "与标准答案一致" : "与标准答案数值等价（本地判定）");
                    q.put("basis", sameText ? "与标准答案一致" : "等价变形（数值等价）");
                    q.put("ref_source", Grade.refSource("right", sameText, !sameText));
                    if ("right".equals(q.optString("verdict"))) right++;
                    else unsure++;
                    qs.put(q);
                    continue;
                }
                // 快速模式：采用合并请求返回的判定（本地已能判对的题在上面就返回了）
                JSONObject pj = preJudged.get(s.optInt("no"));
                if (pj != null && !isSolution) {
                    String verdict = pj.optString("verdict", "unsure");
                    if (!"right".equals(verdict) && !"wrong".equals(verdict)) verdict = "unsure";
                    double conf = Grade.composeConfidence(pj.optDouble("confidence", 0.7),
                            Grade.CONSISTENT_MODEL, type);
                    verdict = Grade.finalize(verdict, conf);
                    q.put("verdict", verdict);
                    q.put("confidence", conf);
                    q.put("error_type", pj.optString("error_type", ""));
                    q.put("reason", pj.optString("reason", ""));
                    q.put("basis", pj.optString("reason", ""));
                    q.put("ref_source", Grade.refSource(verdict, false, false));
                    if ("right".equals(verdict)) right++;
                    else if ("wrong".equals(verdict)) wrong++;
                    else unsure++;
                    qs.put(q);
                    continue;
                }
                if (isSolution) {
                    // 解答题：交给过程判分通道
                    processPending.add(q);
                    qs.put(q);
                    continue;
                }
                JSONObject req = new JSONObject();
                req.put("no", s.optInt("no"));
                req.put("stem", s.optString("stem"));
                req.put("ref", ref);
                req.put("student", sa);
                judgeReq.put(req);
                pending.add(q);
                qs.put(q);
            }

            // 第二步：答案不一致的题，一次请求全部裁决（不是一题一次）
            if (!pending.isEmpty()) {
                stage = "批量裁决";
                stage("有 " + pending.size() + " 题答案不一致，一次性交模型裁决…");
                in0 = Model.usageIn();
                out0 = Model.usageOut();
                long j0 = System.currentTimeMillis();
                JSONObject judged = Model.judgeBatch(db, judgeReq);
                tJudge = System.currentTimeMillis() - j0;
                kJudge = (Model.usageIn() - in0) + (Model.usageOut() - out0);
                for (JSONObject q : pending) {
                    JSONObject jr = judged.optJSONObject(String.valueOf(q.optInt("no")));
                    String verdict = jr == null ? "unsure" : jr.optString("verdict", "unsure");
                    if (!"right".equals(verdict) && !"wrong".equals(verdict)) verdict = "unsure";
                    double conf = jr == null ? 0
                            : Grade.composeConfidence(jr.optDouble("confidence", 0.7), Grade.CONSISTENT_MODEL,
                            q.optInt("type_code", Grade.T_UNKNOWN));
                    verdict = Grade.finalize(verdict, conf);
                    q.put("verdict", verdict);
                    q.put("confidence", conf);
                    q.put("error_type", jr == null ? "" : jr.optString("error_type", ""));
                    q.put("reason", jr == null ? "模型没有返回这道题的判定" : jr.optString("reason", ""));
                    q.put("basis", jr == null ? "模型未返回判定" : jr.optString("reason", "模型裁决"));
                    q.put("ref_source", Grade.refSource(verdict, false, false));
                    if ("right".equals(verdict)) right++;
                    else if ("wrong".equals(verdict)) wrong++;
                    else unsure++;
                }
            }

            // 第三步：解答题走过程判分通道（读解题过程、看关键评分点）
            if (!processPending.isEmpty()) {
                stage = "过程判分";
                stage("有 " + processPending.size() + " 道解答题，正在逐题判解题过程…");
                in0 = Model.usageIn();
                out0 = Model.usageOut();
                long j0 = System.currentTimeMillis();
                for (JSONObject q : processPending) {
                    try {
                        JSONObject pr = Model.judgeProcess(db, q, q.optString("ref_answer", ""),
                                q.optString("student_answer", ""));
                        String verdict = pr.optString("verdict", "unsure");
                        if (!"right".equals(verdict) && !"wrong".equals(verdict)) verdict = "unsure";
                        double conf = Grade.composeConfidence(pr.optDouble("confidence", 0.7),
                                Grade.CONSISTENT_MODEL, Grade.T_SOLUTION);
                        verdict = Grade.finalize(verdict, conf);
                        q.put("verdict", verdict);
                        q.put("confidence", conf);
                        q.put("process_ok", pr.optBoolean("process_ok", true));
                        q.put("error_step", pr.optInt("error_step", 0));
                        // 评分点：模型列出应有关键步骤与缺失的关键步骤
                        JSONArray missing = pr.optJSONArray("missing_points");
                        JSONArray keyPoints = pr.optJSONArray("key_points");
                        q.put("key_points", keyPoints == null ? new JSONArray() : keyPoints);
                        q.put("missing_points", missing == null ? new JSONArray() : missing);
                        String et = pr.optString("error_type", "");
                        if (missing != null && missing.length() > 0 && et.isEmpty()) et = "步骤缺失";
                        q.put("error_type", et);
                        q.put("reason", pr.optString("reason", ""));
                        String basis = pr.optString("reason", "过程判分");
                        if (missing != null && missing.length() > 0)
                            basis = basis + "；缺关键步骤：" + missing.optString(0);
                        else if (pr.optInt("error_step", 0) > 0)
                            basis = basis + "；错在第 " + pr.optInt("error_step", 0) + " 步";
                        q.put("basis", basis);
                        q.put("ref_source", Grade.refSource(verdict, false, false));
                        if ("right".equals(verdict)) right++;
                        else if ("wrong".equals(verdict)) wrong++;
                        else unsure++;
                    } catch (Throwable pe) {
                        // 单题过程判分失败不影响整卷，降级为待确认
                        q.put("verdict", "unsure");
                        q.put("confidence", 0.3);
                        q.put("error_type", "");
                        q.put("reason", "过程判分失败：" + msg(pe));
                        q.put("basis", "过程判分失败");
                        q.put("ref_source", "未判定");
                        unsure++;
                    }
                }
                tJudge += System.currentTimeMillis() - j0;
                kJudge += (Model.usageIn() - in0) + (Model.usageOut() - out0);
            }
            } // end 非极速模式

            stage = "组装记录";
            long total = System.currentTimeMillis() - tStart;

            // 整卷判分自检：答案回代 + 判定分布异常
            String selfCheck = Grade.selfCheck(qs, right, wrong, unsure);
            if (!selfCheck.isEmpty()) Model.log("判分自检：" + selfCheck);

            // 题目级记录：字段齐全的逐题独立落盘，缺失字段的标「数据不完整」
            JSONArray qRecords = new JSONArray();
            int incomplete = 0;
            for (int i = 0; i < qs.length(); i++) {
                JSONObject q = qs.optJSONObject(i);
                if (q == null) continue;
                boolean ok = Grade.complete(q);
                try {
                    q.put("data_complete", ok);
                    if (!ok) {
                        q.put("incomplete_reason", q.optBoolean("locate_failed", false)
                                ? "定位失败" : "字段缺失");
                        incomplete++;
                    }
                } catch (Exception ignored) { }
                qRecords.put(q);
            }

            rec = new JSONObject();
            rec.put("id", "r" + System.currentTimeMillis());
            rec.put("ts", System.currentTimeMillis());
            JSONArray imgs = new JSONArray();
            imgs.put(img.getAbsolutePath());
            rec.put("imgs", imgs);
            rec.put("pages", 1);
            rec.put("total", qs.length());
            rec.put("right", right);
            rec.put("wrong", wrong);
            rec.put("unsure", unsure);
            rec.put("score", qs.length() == 0 ? 0 : Math.round(right * 100f / qs.length()));
            rec.put("questions", qRecords);
            rec.put("model_vision", db.modelVision());
            rec.put("model_text", db.modelText());
            rec.put("grade_mode", db.gradeMode());
            rec.put("tokens_in", Model.usageIn());
            rec.put("tokens_out", Model.usageOut());
            rec.put("ms_total", total);
            rec.put("ms_recog", tRecog);
            rec.put("ms_solve", tSolve);
            rec.put("ms_judge", tJudge);
            rec.put("tok_recog", kRecog);
            rec.put("tok_solve", kSolve);
            rec.put("tok_judge", kJudge);
            // 评测预留字段：提示词版本、数据完整性、自检结论
            rec.put("prompt_version", Model.PROMPT_VERSION);
            rec.put("incomplete", incomplete);
            rec.put("self_check", selfCheck);
            rec.put("recognize_check", chkSummary);
            rec.put("locate_failed", chkFailed);
        } catch (Throwable e) {
            err = stage + "失败：" + msg(e);
            Model.log("grade 失败 @" + stage + "：" + msg(e));
        }
        } // end else（未命中缓存才走模型）

        // 首次批改成功后写缓存：下次同一张图直接复用，结果不再漂移
        if (!fromCache && rec != null && err == null) {
            JSONArray cq = rec.optJSONArray("questions");
            if (cq != null && cq.length() > 0) {
                boolean saved = new ResultCache(db).save(cacheKey, cq,
                        rec.optInt("right"), rec.optInt("wrong"), rec.optInt("unsure"));
                Model.log("整卷缓存写入 " + (saved ? "成功" : "失败") + " key=" + cacheKey);
            }
        }

        // 收尾：把结果与失败原因都写回状态文件，App 重开能读回来
        if (rec != null) {
            // 记录必须落盘：写入失败要报错，不能显示成功却没存下来
            if (!db.saveRecord(rec)) {
                err = "批改完成，但记录没有写进本机，请检查存储空间";
                rec = null;
            } else {
                // 题目级记录：逐题独立落盘，供将来的评测取样
                int savedQ = db.saveQuestionRecords(rec.optString("id"), rec.optJSONArray("questions"));
                if (savedQ > 0) {
                    try { rec.put("q_records", savedQ); } catch (Exception ignored) { }
                    db.saveRecord(rec);
                }
            }
        }

        job.msTotal = System.currentTimeMillis() - tStart;
        job.msRecog = tRecog;
        job.msSolve = tSolve;
        job.msJudge = tJudge;
        job.tokTotal = Model.usageIn() + Model.usageOut();
        job.state = err == null ? "done" : "failed";
        job.error = err == null ? "" : err;
        job.save(db);

        Listener l = listener;
        if (l != null) l.onFinished(rec, err);
    }

    static String norm(String s) {
        return Grade.norm(s);
    }

    /** 极速模式单题：模型同图返回的作答/正确答案/判定 + 本地数值复核。 */
    JSONObject buildFastQuestion(JSONObject s) throws Exception {
        String sa = s.optString("student_answer", "");
        String ref = s.optString("ref_answer", "");
        String verdict = s.optString("verdict", "unsure");
        JSONObject q = new JSONObject();
        q.put("no", s.optInt("no"));
        q.put("stem", "");              // 极速模式不输出题干，点「解析」时再按题目框读图
        q.put("group", "");
        q.put("student_answer", sa);
        q.put("ref_answer", ref);
        q.put("box", s.optJSONObject("box"));
        q.put("answer_box", JSONObject.NULL);
        q.put("type", "计算");
        q.put("type_code", Grade.T_CALC);
        q.put("showSteps", 0);

        String saTrim = sa.trim();
        if (saTrim.isEmpty() || "null".equalsIgnoreCase(saTrim)) {
            q.put("verdict", "unsure");
            q.put("confidence", 0.3);
            q.put("unanswered", true);
            q.put("error_type", "");
            q.put("reason", "未作答（图中未见学生写的答案）");
            q.put("basis", "未作答");
            q.put("ref_source", ref.isEmpty() ? "未判定" : "模型同图求解");
            return q;
        }
        // 本地数值复核：与正确答案数值等价直接判对；两边都是数且不等直接判错
        if (!ref.trim().isEmpty()) {
            if (Grade.norm(sa).equals(Grade.norm(ref)) || Model.numEqual(sa, ref)) {
                verdict = "right";
            } else {
                Double a = Model.numValue(sa), b = Model.numValue(ref);
                if (a != null && b != null) verdict = "wrong";
            }
        }
        if (!"right".equals(verdict) && !"wrong".equals(verdict)) verdict = "unsure";
        double conf = ("right".equals(verdict) || "wrong".equals(verdict)) ? 0.95 : 0.5;
        q.put("verdict", verdict);
        q.put("confidence", conf);
        q.put("error_type", "wrong".equals(verdict) ? "计算失误" : "");
        q.put("reason", "极速模式：同图求解并判分" + (ref.isEmpty() ? "" : "，正确答案 " + ref));
        q.put("basis", "极速模式同图判定");
        q.put("ref_source", "极速模式");
        return q;
    }

    static String msg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
