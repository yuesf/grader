package com.yuesf.grader;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity implements Overlay.Listener {

    static final int REQ_CAP = 11, REQ_PICK = 12, REQ_EXPORT = 21, REQ_IMPORT = 22;

    static final int C_BG = 0xFFF5F6F8, C_CARD = 0xFFFFFFFF, C_LINE = 0xFFE6E8EB;
    static final int C_TXT = 0xFF1B1F24, C_SUB = 0xFF6B7280;
    static final int C_OK = 0xFF12A150, C_BAD = 0xFFE5484D, C_WARN = 0xFFF5A623, C_BRAND = 0xFF2563EB;

    Store db;
    int tab = 0;               // 0 批改 1 历史 2 设置
    boolean explaining = false;
    int explainQi = -1;

    LinearLayout body;         // 普通内容区
    FrameLayout overlayBox;    // 原图区
    Overlay overlay;
    ScrollView scroll;

    JSONObject paper;          // 当前卷子
    File currentImg;
    Uri captureUri;
    boolean busy = false;
    JSONObject shownPaper;     // 已经交给 Overlay 的那份，用来避免重复解码/重置缩放
    Bitmap shownBmp;
    String explainErr = null;  // 解析失败原因，非空时解析页显示重试

    // 批改进度状态（选了图立刻显示图 + 进度，失败保留图并给原因）
    boolean grading = false;
    volatile String gradeStage = "";
    String gradeErr = null;
    volatile File pendingImg = null;
    Uri pendingUri = null;
    TextView stageTv = null;
    String lastTiming = "";
    // 同一张图重试时不重复识别：识别缓存放在 GradeJob（落盘），App 退出也不丢
    // 已经展示过的任务 id，避免回 App 时又自动弹回上一份结果
    String shownJobId = "";
    // 阶段计时：每秒钟刷新“已 N 秒”，用户能看出卡在哪一步
    final Handler ticker = new Handler(Looper.getMainLooper());
    Runnable tickRun;
    volatile long stageStart = 0;
    volatile String stageBase = "";

    TextView tab0, tab1, tab2;

    final java.util.List<String> modelIds = new java.util.ArrayList<>();
    ArrayAdapter<String> adVision, adText;
    Spinner spVision, spText;
    String pickedVision = "", pickedText = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        db = new Store(this);
        Model.setLogFile(new File(getFilesDir(), "net.log"));
        // 端侧 MCP 握手：注册凭证提供者，让 DeviceModel 能拿到运行凭证
        Handshake.install();
        migrateBase();
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 99);
        }
        // 批改进度通知（前台服务需要）。用户拒绝也不影响批改，只是看不到常驻通知
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 98);
        }
        // 读相册图片（Android 13+ 用 READ_MEDIA_IMAGES，更早用 READ_EXTERNAL_STORAGE）
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES}, 97);
        }
        buildUi();
        restoreJob();
        render();
        try { Diag.dump(this, db); } catch (Exception ignored) { }
        handleExternalImage(getIntent());
    }

    /**
     * 外部传图：从别的 App 分享图片过来时直接开批。
     * 收到的 intent 里带 data Uri（image/*），直接进入批改流程。
     */
    void handleExternalImage(Intent intent) {
        if (intent == null) return;
        // 两种来源：ACTION_SEND 用 EXTRA_STREAM，ACTION_VIEW/SEND 用 data Uri
        Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (u == null) u = intent.getData();
        if (u == null) return;
        String type = intent.getType();
        if (type != null && !type.startsWith("image/")) return;
        // 取 URI 的读权限：外部分享的图片权限是一次性的，
        // 不持久化的话 Activity 一重建就读不到了。
        try {
            getContentResolver().takePersistableUriPermission(u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {
            // 非持久化授权（普通分享）拿不到就算了，至少这次能读
        }
        // 清掉 intent，避免返回时重复触发
        intent.setData(null);
        intent.removeExtra(Intent.EXTRA_STREAM);
        if (!db.hasApi()) { toast("先到设置里配置模型"); tab = 2; render(); return; }
        startGrade(u);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回 App 时把上次没批完的任务捡回来：进度页继续显示，批完了直接进结果页
        restoreJob();
        if (grading) render();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleExternalImage(intent);
    }

    /**
     * 从状态文件恢复「进行中的批改」。
     * App 被杀掉重开、或者用户退出后再回来，都靠这里把进度接上。
     */
    void restoreJob() {
        GradeJob j = GradeJob.load(db);
        if (j == null) return;
        if (!j.exists()) return;
        // 这个任务的结果已经给用户看过了，别再自动弹回结果页
        if (j.id.equals(shownJobId)) return;

        File f = j.imgFile();
        if (f != null && f.exists()) pendingImg = f;
        if (j.uri != null && !j.uri.isEmpty()) pendingUri = Uri.parse(j.uri);

        if ("running".equals(j.state)) {
            // 状态是「进行中」，但服务可能已经不在了（进程被系统杀掉）
            if (GradeService.isRunning()) {
                grading = true;
                gradeStage = j.stage;
                stageBase = j.stage;
                stageStart = j.stageStart;
                gradeErr = null;
            } else {
                // 服务没了但任务还在：告诉用户可以重试，别假装还在跑
                grading = false;
                gradeErr = "上次批改被中断（App 被系统回收）。图片还在，点「重试这张」继续，"
                        + "已识别结果会复用，不重复上传识别。";
                gradeStage = j.stage;
                stageBase = j.stage;
                stageStart = j.stageStart;
            }
            return;
        }

        if ("failed".equals(j.state)) {
            grading = false;
            gradeErr = j.error == null || j.error.isEmpty() ? "上次批改失败" : j.error;
            gradeStage = j.stage;
            stageBase = j.stage;
            stageStart = j.stageStart;
            return;
        }

        // done：结果已经落盘了，去历史里找这条记录
        grading = false;
        gradeErr = null;
        List<JSONObject> all = db.listRecords();
        if (!all.isEmpty()) {
            paper = all.get(0);
            currentImg = null;
        }
    }

    /** 纠正已知失效的 MiniMax 老域名；顺手补上漏写的 /v1。自定义地址不动。 */
    void migrateBase() {
        String b = db.apiBase();
        if (b == null || b.isEmpty()) return;
        String low = b.toLowerCase();
        if (low.contains("minimax.chat") || low.contains("minimaxi")) {
            db.put("apiBase", "https://api.minimax.cn/v1");
            return;
        }
        String n = Model.normBase(b);
        if (!n.equals(b)) db.put("apiBase", n);
    }

    /* ---------------- 基础 ---------------- */

    int dp(float v) { return (int) (v * getResources().getDisplayMetrics().density); }

    GradientDrawable bg(int color, int stroke, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    TextView tv(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(bg(C_CARD, C_LINE, 12));
        l.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.bottomMargin = dp(12);
        l.setLayoutParams(p);
        return l;
    }

    TextView button(String text, int bgColor, int textColor, boolean filled) {
        TextView t = tv(text, 14, textColor, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(11), dp(12), dp(11));
        t.setBackground(filled ? bg(bgColor, 0, 10) : bg(C_CARD, C_LINE, 10));
        return t;
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(C_CARD);
        header.setPadding(dp(14), dp(10), dp(14), dp(10));
        header.addView(tv("拍照阅卷", 16, C_TXT, true));
        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout stage = new FrameLayout(this);
        stage.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1f));

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), dp(12), dp(12), dp(12));
        scroll.addView(body);
        stage.addView(scroll);

        overlayBox = new FrameLayout(this);
        overlayBox.setBackgroundColor(0xFF101216);
        overlay = new Overlay(this);
        overlay.setListener(this);
        overlayBox.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlayBox.setVisibility(View.GONE);
        stage.addView(overlayBox);

        root.addView(stage);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setBackgroundColor(C_CARD);
        footer.setPadding(dp(4), dp(6), dp(4), dp(6));
        tab0 = tabBtn("批改", 0);
        tab1 = tabBtn("历史", 1);
        tab2 = tabBtn("设置", 2);
        footer.addView(tab0); footer.addView(tab1); footer.addView(tab2);
        root.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
    }

    TextView tabBtn(String name, final int idx) {
        TextView t = tv(name, 13, C_SUB, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(9), 0, dp(9));
        t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        t.setOnClickListener(v -> {
            tab = idx;
            explaining = false;
            explainQi = -1;
            render();
        });
        return t;
    }

    /* ---------------- 路由 ---------------- */

    void render() {
        tab0.setTextColor(tab == 0 ? C_BRAND : C_SUB);
        tab1.setTextColor(tab == 1 ? C_BRAND : C_SUB);
        tab2.setTextColor(tab == 2 ? C_BRAND : C_SUB);

        if (explaining) { showExplain(); return; }
        if (tab == 0 && (grading || gradeErr != null)) { renderProgress(); return; }
        if (paper != null && tab == 0) { showPaper(); return; }

        scroll.setVisibility(View.VISIBLE);
        overlayBox.setVisibility(View.GONE);
        body.removeAllViews();

        if (tab == 0) renderCapture();
        else if (tab == 1) renderHistory();
        else renderSettings();
    }

    /* ---------------- 批改页 ---------------- */

    void renderCapture() {
        LinearLayout c = card();
        c.addView(tv("拍一张试卷", 15, C_TXT, true));
        TextView hint = tv("拍完直接在照片上标对错；做错的题旁边有「解析」按钮。", 12, C_SUB, false);
        hint.setPadding(0, dp(6), 0, dp(10));
        c.addView(hint);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        TextView cap = button("拍照", C_BRAND, Color.WHITE, true);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, -2, 1f);
        p1.rightMargin = dp(8);
        cap.setLayoutParams(p1);
        cap.setOnClickListener(v -> doCapture());

        TextView pick = button("从相册选", 0, C_TXT, false);
        pick.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        pick.setOnClickListener(v -> doPick());

        row.addView(cap); row.addView(pick);
        c.addView(row);

        if (!db.hasApi()) {
            TextView warn = tv("未配置模型，无法识别试卷。请到「设置」填写接口与 Key。", 12, C_BAD, false);
            warn.setPadding(0, dp(10), 0, 0);
            c.addView(warn);
        }
        body.addView(c);

        // 批改流程：只有一个档次，没有可切换的档位
        LinearLayout mc = card();
        mc.addView(tv("批改流程", 15, C_TXT, true));
        TextView mh = tv("识别 → 本地验算 → 求解判分 → 批量裁决 → 解答题过程判分。\n"
                + "识别引擎：" + ("device".equals(db.recognizer()) ? "手机端侧模型" : "云端识图模型")
                + "。端侧模型只承担识别，求解与判分仍走云端。", 11, C_SUB, false);
        mh.setPadding(0, dp(8), 0, 0);
        mc.addView(mh);
        body.addView(mc);

        List<JSONObject> all = db.listRecords();
        if (!all.isEmpty()) {
            LinearLayout t = card();
            t.addView(tv("最近一次", 13, C_SUB, true));
            JSONObject r = all.get(0);
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(0, dp(8), 0, 0);
            line.addView(tv(fmt(r.optLong("ts")) + " · " + r.optInt("total") + " 题 · "
                    + r.optInt("right") + " 对 " + r.optInt("wrong") + " 错", 13, C_TXT, false),
                    new LinearLayout.LayoutParams(0, -2, 1f));
            line.addView(tv("查看 ›", 13, C_BRAND, true));
            line.setOnClickListener(v -> openRecord(r));
            t.addView(line);
            body.addView(t);
        }
    }

    // 结果页：原图 + 勾叉
    void showPaper() {
        scroll.setVisibility(View.GONE);
        overlayBox.setVisibility(View.VISIBLE);

        // 同一份卷子反复 render（比如从解析页返回）不再重新解码，也不重置缩放
        if (shownPaper != paper || shownBmp == null) {
            File f = currentImg;
            if (f == null) {
                JSONArray imgs = paper.optJSONArray("imgs");
                if (imgs != null && imgs.length() > 0) f = new File(imgs.optString(0));
            }
            Bitmap bm = f != null && f.exists() ? decode(f, 2600) : null;
            if (bm == null) {
                toast("原图丢失");
                paper = null;
                render();
                return;
            }
            shownPaper = paper;
            shownBmp = bm;
            overlay.setPaper(bm, paper);
        }

        // 顶部工具条
        overlayBox.removeAllViews();
        overlayBox.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xCC000000);
        bar.setPadding(dp(10), dp(8), dp(10), dp(8));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        bar.setLayoutParams(bp);

        TextView back = tv("‹ 返回", 13, Color.WHITE, true);
        back.setPadding(0, dp(4), dp(12), dp(4));
        back.setOnClickListener(v -> {
            paper = null;
            currentImg = null;
            shownPaper = null;
            shownBmp = null;
            // 任务已经看过并退出了：清掉状态文件，回 App 不会再弹回来
            new GradeJob(db).clear(db);
            shownJobId = "";
            render();
        });
        bar.addView(back);

        bar.addView(tv(paper.optInt("right") + " 对 · " + paper.optInt("wrong") + " 错"
                + (paper.optInt("unsure") > 0 ? " · " + paper.optInt("unsure") + " 待确认" : ""),
                12, Color.WHITE, false), new LinearLayout.LayoutParams(0, -2, 1f));

        TextView toggle = tv("隐藏标记", 12, Color.WHITE, true);
        toggle.setPadding(dp(8), dp(4), 0, dp(4));
        toggle.setOnClickListener(v -> {
            boolean on = "隐藏标记".contentEquals(toggle.getText());
            overlay.setShowMarks(!on);
            toggle.setText(on ? "显示标记" : "隐藏标记");
        });
        bar.addView(toggle);

        overlayBox.addView(bar);

        // 底部耗时/用量：一眼看出慢在哪一段
        long totalMs = paper.optLong("ms_total");
        if (totalMs > 0) {
            // 只有一个批改档次了，旧的 ultra/fast/standard 记录按老名字显示
            String gm = paper.optString("grade_mode");
            String modeLabel = "ultra".equals(gm) ? " · 极速" : "fast".equals(gm) ? " · 均衡"
                    : "standard".equals(gm) ? " · 标准" : "";
            String infoText = timingText(totalMs, paper.optLong("ms_recog"), paper.optLong("ms_solve"),
                    paper.optLong("ms_judge"), paper.optLong("tokens_in") + paper.optLong("tokens_out"))
                    + modeLabel;
            TextView info = tv(infoText, 11, Color.WHITE, false);
            info.setBackgroundColor(0xCC000000);
            info.setPadding(dp(8), dp(5), dp(8), dp(5));
            FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
            ip.leftMargin = dp(8);
            ip.bottomMargin = dp(8);
            info.setLayoutParams(ip);
            overlayBox.addView(info);
        }
    }

    void openRecord(JSONObject rec) {
        paper = rec;
        currentImg = null;
        tab = 0;
        render();
    }

    /* ---------------- 解析页 ---------------- */

    void showExplain() {
        scroll.setVisibility(View.VISIBLE);
        overlayBox.setVisibility(View.GONE);
        body.removeAllViews();

        final JSONArray qs = paper == null ? null : paper.optJSONArray("questions");
        if (qs == null || explainQi < 0 || explainQi >= qs.length()) {
            explaining = false;
            render();
            return;
        }
        final JSONObject q = qs.optJSONObject(explainQi);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2);
        np.bottomMargin = dp(10);
        nav.setLayoutParams(np);

        TextView back = tv("‹ 返回原卷", 14, C_BRAND, true);
        back.setPadding(0, dp(6), dp(10), dp(6));
        back.setOnClickListener(v -> { explaining = false; explainQi = -1; render(); });
        nav.addView(back);
        nav.addView(tv("第 " + q.optInt("no") + " 题", 13, C_SUB, false), new LinearLayout.LayoutParams(0, -2, 1f));
        body.addView(nav);

        LinearLayout c1 = card();
        c1.addView(tv("第 " + q.optInt("no") + " 题", 12, C_SUB, true));
        String stemText = q.optString("stem", "");
        if (stemText.trim().isEmpty()) stemText = "正在按图读取题目…";
        TextView stem = tv(stemText, 16, C_TXT, false);
        stem.setPadding(0, dp(8), 0, 0);
        c1.addView(stem);
        if (q.optBoolean("verdict_fixed", false)) {
            TextView fixed = tv("已根据重新核对的结果修正这道题的判定："
                    + ("right".equals(q.optString("verdict")) ? "对" : "错"), 11, C_OK, true);
            fixed.setPadding(0, dp(6), 0, 0);
            c1.addView(fixed);
        }
        body.addView(c1);

        LinearLayout c2 = card();
        c2.addView(tv("解题步骤", 14, C_TXT, true));

        JSONArray steps = q.optJSONArray("steps");
        // 渲染前按当前规则重算一遍：复算不通过（或终值不等于正确答案）的旧步骤不再「隐藏了事」，
        // 而是丢弃并重新生成，确保解析页展示的每一步都是经过复算的正确步骤。
        String answer = explainAnswer(q);
        reverify(steps, answer);
        if (hasFailedSteps(steps)) {
            try { q.remove("steps"); } catch (Exception ignored) { }
            steps = null;
        }
        if (steps == null || steps.length() == 0) {
            if (explainErr != null) {
                TextView e = tv("解析失败：" + explainErr, 13, C_BAD, false);
                e.setPadding(0, dp(8), 0, 0);
                c2.addView(e);
                TextView retry = button("重试", C_BRAND, Color.WHITE, true);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
                rp.topMargin = dp(10);
                retry.setLayoutParams(rp);
                retry.setOnClickListener(v -> { explainErr = null; render(); });
                c2.addView(retry);
            } else {
                c2.addView(tv(q.optString("stem", "").trim().isEmpty()
                        ? "正在按图读取题目并生成解题步骤…" : "正在生成解题步骤…", 13, C_SUB, false));
                if (!busy) generateSteps(q);
            }
            body.addView(c2);
            return;
        }

        int visible = 0;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) continue;
            if ("false".equals(String.valueOf(s.opt("verified")))) continue; // 复算未过的旧步骤不走这里
            // 所有通过校验的步骤一次性展示，不再需要点「下一步」
            c2.addView(stepRow(visible + 1, s.optString("desc"), s.optString("expr"), s.optString("result")));
            visible++;
        }

        body.addView(c2);
    }

    LinearLayout stepRow(int idx, String desc, String expr, String result) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
        rp.topMargin = dp(10);
        row.setLayoutParams(rp);

        TextView num = tv(String.valueOf(idx), 12, Color.WHITE, true);
        num.setGravity(Gravity.CENTER);
        num.setBackground(bg(C_BRAND, 0, 20));
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(22), dp(22));
        np.rightMargin = dp(8);
        num.setLayoutParams(np);
        row.addView(num);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        col.addView(tv(desc, 14, C_TXT, false));
        if (!expr.isEmpty()) {
            String line = (result.isEmpty() || expr.contains("=")) ? expr : expr + " = " + result;
            col.addView(tv(line, 13, C_SUB, false));
        }
        row.addView(col);
        return row;
    }

    /** 对（可能来自缓存的）步骤重新做符号复算：校验规则升级后旧记录也能受益。 */
    void reverify(JSONArray steps, String answer) {
        if (steps == null) return;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) continue;
            Boolean ok = Model.verify(s.optString("expr"), s.optString("result"));
            try { s.put("verified", ok == null ? "unknown" : String.valueOf(ok)); }
            catch (Exception ignored) { }
        }
        // 最后一步结果必须等于已知正确答案（仅当两边都是纯数值时可校验）
        if (Model.finalAnswerIssue(steps, answer) != null) {
            for (int i = steps.length() - 1; i >= 0; i--) {
                JSONObject s = steps.optJSONObject(i);
                if (s != null) {
                    try { s.put("verified", "false"); } catch (Exception ignored) { }
                    break;
                }
            }
        }
    }

    boolean hasFailedSteps(JSONArray steps) {
        if (steps == null) return false;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s != null && "false".equals(String.valueOf(s.opt("verified")))) return true;
        }
        return false;
    }

    /** 这道题当前应采用的标准答案：含□/口算以本地解出的为准，其余用记录里的标准答案。 */
    String explainAnswer(JSONObject q) {
        String local = Model.localAnswer(q.optString("stem", ""));
        if (local != null && !local.isEmpty()) return local;
        return q.optString("ref_answer", "");
    }

    void generateSteps(final JSONObject q) {
        if (!db.hasApi()) {
            explainErr = "未配置模型，请到「设置」填写接口与 Key";
            render();
            return;
        }
        busy = true;
        new Thread(() -> {
            String err = null;
            JSONArray steps = null;
            String newStem = null, newAnswer = null;
            try {
                String stem = q.optString("stem", "");
                if (stem.trim().isEmpty()) {
                    // 极速模式没有存题干：按题目框从原图裁出这道题，读题 + 求解 + 步骤一次完成
                    String imgPath = null;
                    JSONArray imgs = paper == null ? null : paper.optJSONArray("imgs");
                    if (imgs != null && imgs.length() > 0) imgPath = imgs.optString(0);
                    File imgFile = imgPath == null ? null : new File(imgPath);
                    if (imgFile == null || !imgFile.exists()) throw new Exception("原图丢失，无法读取题目");
                    JSONObject res = Model.explainFromImage(db, imgFile, q.optJSONObject("box"));
                    steps = res.optJSONArray("steps");
                    newStem = res.optString("stem", "");
                    newAnswer = res.optString("answer", "");
                } else {
                    JSONObject res = Model.explain(db, q, explainAnswer(q));
                    steps = res.optJSONArray("steps");
                    newAnswer = res.optString("answer", "");
                }
                String ans = (newAnswer != null && !newAnswer.isEmpty()) ? newAnswer : explainAnswer(q);
                // 含□/口算题以本地解出的答案为准
                String local = Model.localAnswer(newStem == null ? stem : newStem);
                if (local != null && !local.isEmpty()) { newAnswer = local; ans = local; }
                reverify(steps, ans);
                if (hasFailedSteps(steps)) throw new Exception("生成的步骤仍未通过复算校验，请重试");
            } catch (Throwable e) {
                err = msg(e);
            }
            final JSONArray st = steps;
            final String em = err;
            final String ns = newStem;
            final String na = newAnswer;
            runOnUiThread(() -> {
                busy = false;
                if (st == null || st.length() == 0) {
                    explainErr = em == null ? "模型没有返回步骤" : em;
                    render();
                    return;
                }
                explainErr = null;
                try {
                    if (ns != null && !ns.isEmpty()) q.put("stem", ns);
                    if (na != null && !na.isEmpty()) q.put("ref_answer", na);
                    q.put("steps", st);
                    q.remove("showSteps"); // 旧记录里的分步状态不再使用
                    // 生成步骤后重新核对判定：用重新求出的正确答案比对学作答，不对就修正
                    recheckVerdict(q, na != null && !na.isEmpty() ? na : explainAnswer(q));
                    saveCurrent();
                } catch (Exception ignored) { }
                render();
            });
        }).start();
    }

    /**
     * 解析生成后复核批改结果：用重新求出的正确答案比对学作答。
     * 只有能确定对错（精确一致 / 数值等价 / 两边都是数且不等）时才改判定，改完同步更新分数并让原图标记重绘。
     */
    void recheckVerdict(JSONObject q, String answer) {
        if (q == null || answer == null || answer.trim().isEmpty()) return;
        String sa = q.optString("student_answer", "").trim();
        if (sa.isEmpty() || "null".equalsIgnoreCase(sa)) return;
        boolean exact = Grade.norm(sa).equals(Grade.norm(answer));
        boolean numEq = !exact && Model.numEqual(sa, answer);
        Double a = Model.numValue(sa), b = Model.numValue(answer);
        boolean numNe = !exact && !numEq && a != null && b != null;
        if (!exact && !numEq && !numNe) return;   // 无法确定，保持原判定
        String want = (exact || numEq) ? "right" : "wrong";
        String old = q.optString("verdict", "");
        if (want.equals(old)) return;
        try {
            q.put("verdict", want);
            q.put("confidence", 0.95);
            q.put("error_type", "wrong".equals(want) ? "计算失误" : "");
            q.put("reason", "解析复核修正：正确答案 " + answer + "，学生作答 " + sa
                    + " → " + ("right".equals(want) ? "对" : "错"));
            q.put("basis", "解析复核修正判定");
            q.put("verdict_fixed", true);
            recalcCounts();
            shownPaper = null;   // 让返回原卷时重画勾叉
            shownBmp = null;
            toast("已复核并修正第 " + q.optInt("no") + " 题判定");
        } catch (Exception ignored) { }
    }

    /** 判定被修正后重算整卷 对/错/待确认 与得分。 */
    void recalcCounts() {
        JSONArray qs = paper == null ? null : paper.optJSONArray("questions");
        if (qs == null) return;
        int r = 0, w = 0, u = 0;
        for (int i = 0; i < qs.length(); i++) {
            JSONObject x = qs.optJSONObject(i);
            if (x == null) continue;
            String v = x.optString("verdict", "");
            if ("right".equals(v)) r++;
            else if ("wrong".equals(v)) w++;
            else u++;
        }
        try {
            paper.put("right", r);
            paper.put("wrong", w);
            paper.put("unsure", u);
            paper.put("score", qs.length() == 0 ? 0 : Math.round(r * 100f / qs.length()));
        } catch (Exception ignored) { }
    }

    @Override
    public void onExplain(int qIndex) {
        explainQi = qIndex;
        explaining = true;
        render();
    }

    /* ---------------- 拍照与批改 ---------------- */

    void doCapture() {
        if (!db.hasApi()) { toast("先到设置里配置模型"); tab = 2; render(); return; }
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, "p_" + System.currentTimeMillis() + ".jpg");
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            captureUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, captureUri);
            startActivityForResult(i, REQ_CAP);
        } catch (Exception e) {
            dialog("打不开相机", e.getMessage());
        }
    }

    void doPick() {
        if (!db.hasApi()) { toast("先到设置里配置模型"); tab = 2; render(); return; }
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        startActivityForResult(Intent.createChooser(i, "选择试卷照片"), REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK) return;
        if (req == REQ_EXPORT) {
            Uri out = data == null ? null : data.getData();
            if (out == null) { toast("没有拿到导出位置"); return; }
            try {
                java.io.OutputStream os = getContentResolver().openOutputStream(out, "wt");
                if (os == null) throw new Exception("无法打开导出文件");
                os.write(db.exportJson().getBytes("UTF-8"));
                os.flush();
                os.close();
                toast("配置已导出（含 API Key，请妥善保管）");
            } catch (Exception e) {
                dialog("导出失败", msg(e));
            }
            return;
        }
        if (req == REQ_IMPORT) {
            Uri in = data == null ? null : data.getData();
            if (in == null) { toast("没有选中配置文件"); return; }
            try {
                InputStream is = getContentResolver().openInputStream(in);
                if (is == null) throw new Exception("无法打开配置文件");
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                is.close();
                String summary = db.importJson(new String(bos.toByteArray(), "UTF-8"));
                modelIds.clear();
                tab = 2;
                render();
                dialog("配置已导入", summary);
            } catch (Exception e) {
                dialog("导入失败", e.getMessage() == null ? "文件格式不对" : e.getMessage());
            }
            return;
        }
        Uri uri = req == REQ_CAP ? captureUri : (data == null ? null : data.getData());
        if (uri == null) { toast("没有拿到图片"); return; }
        startGrade(uri);
    }

    /** 进入批改：先把图压好落盘，再交给前台服务去跑（Activity 退出不影响）。 */
    void startGrade(Uri uri) {
        if (grading || GradeService.isRunning()) { toast("正在批改，请稍等"); return; }
        gradeErr = null;
        lastTiming = "";
        paper = null;
        tab = 0;
        // 先把图片落到应用私有目录：服务要独立于 Activity 拿到这张图
        final Uri src = uri;
        new Thread(() -> {
            String err = null;
            File img = null;
            try {
                img = saveImage(src);
            } catch (Throwable e) {
                err = "读取图片失败：" + Grader.msg(e);
            }
            final File f = img;
            final String e2 = err;
            if (e2 != null || f == null) {
                runOnUiThread(() -> {
                    gradeErr = e2 == null ? "读取图片失败" : e2;
                    grading = false;
                    render();
                });
                return;
            }
            // 图片压好后立刻启动前台服务——这一步不能依赖 Activity 还在，
            // 否则用户在这几百毫秒里退出 App，批改就永远不会开始。
            String jobId = "j" + System.currentTimeMillis();
            GradeService.start(this, f.getAbsolutePath(), src.toString(), jobId);
            runOnUiThread(() -> {
                currentImg = f;
                pendingImg = f;
                pendingUri = src;
                grading = true;
                gradeStage = "正在读取图片…";
                stageBase = gradeStage;
                stageStart = System.currentTimeMillis();
                stopTicker();
                render();
            });
        }).start();
    }

    /** 后台线程更新阶段文案，只改文字，不整页重绘。 */
    void setStage(final String s) {
        stageBase = s;
        stageStart = System.currentTimeMillis();
        gradeStage = s;
        runOnUiThread(() -> {
            if (stageTv != null) stageTv.setText(stageLabel());
        });
    }

    /** 当前阶段文案：超过 3 秒附带已用时，避免用户以为卡死。 */
    String stageLabel() {
        long s = (System.currentTimeMillis() - stageStart) / 1000;
        return s >= 3 ? stageBase + "（已 " + s + " 秒）" : stageBase;
    }

    /**
 * 进度轮询：批改跑在前台服务里，Activity 只是个观察者——这样 Activity 被销毁也不影响批改，
 * 用户回到 App 时读到的就是最新的阶段。300ms 一轮，批完能尽快切到结果页。
 */
    void startTicker() {
        stopTicker();
        tickRun = new Runnable() {
            public void run() {
                if (!grading) return;
                pollJob();
                ticker.postDelayed(this, 300);
            }
        };
        ticker.postDelayed(tickRun, 300);
    }

    /** 读状态文件刷新阶段文案；发现批完或失败就切到结果页/失败页。 */
    void pollJob() {
        GradeJob j = GradeJob.load(db);
        if (j == null) return;
        if (!"running".equals(j.state)) {
            // 批完了或者失败了
            if ("done".equals(j.state)) {
                List<JSONObject> all = db.listRecords();
                if (!all.isEmpty()) {
                    paper = all.get(0);
                    currentImg = null;
                    grading = false;
                    gradeErr = null;
                    shownPaper = null;
                    shownBmp = null;
                    shownJobId = j.id;
                    tab = 0;
                    render();
                    return;
                }
            } else if ("failed".equals(j.state)) {
                grading = false;
                gradeErr = j.error == null || j.error.isEmpty() ? "批改失败" : j.error;
                gradeStage = j.stage;
                stageBase = j.stage;
                stageStart = j.stageStart;
                render();
                return;
            }
        } else {
            gradeStage = j.stage;
            stageBase = j.stage;
            stageStart = j.stageStart;
        }
        if (stageTv != null) stageTv.setText(stageLabel());
    }

    void stopTicker() {
        if (tickRun != null) {
            ticker.removeCallbacks(tickRun);
            tickRun = null;
        }
    }

    @Override
    protected void onDestroy() {
        stopTicker();
        super.onDestroy();
    }

    void showPendingImg(final File f) {
        runOnUiThread(() -> {
            pendingImg = f;
            if (grading) render();
        });
    }

    static String secs(long ms) {
        return String.format(Locale.CHINA, "%.1fs", ms / 1000.0);
    }

    static String timingText(long total, long recog, long solve, long judge, long tok) {
        StringBuilder sb = new StringBuilder();
        sb.append("总 ").append(secs(total));
        if (recog > 0) sb.append(" · 识别 ").append(secs(recog));
        if (solve > 0) sb.append(" · 求解 ").append(secs(solve));
        if (judge > 0) sb.append(" · 判分 ").append(secs(judge));
        if (tok > 0) sb.append(" · ").append(tok).append(" tokens");
        return sb.toString();
    }

    Bitmap decode(File f, int max) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int s = 1;
            while (o.outWidth / (s * 2) > max || o.outHeight / (s * 2) > max) s *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = s;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
        } catch (Exception e) {
            return null;
        }
    }

    /** 进度页：照片 + 当前阶段；失败时保留照片并显示真实原因。 */
    void renderProgress() {
        scroll.setVisibility(View.VISIBLE);
        overlayBox.setVisibility(View.GONE);
        body.removeAllViews();
        stageTv = null;

        if (pendingImg != null && pendingImg.exists()) {
            LinearLayout c = card();
            c.addView(tv("本次照片", 12, C_SUB, true));
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setBackgroundColor(0xFFEDEFF2);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(-1, dp(300));
            ip.topMargin = dp(8);
            iv.setLayoutParams(ip);
            Bitmap b = decode(pendingImg, 1400);
            if (b != null) iv.setImageBitmap(b);
            else c.addView(tv("图片预览失败（文件无法解码）", 12, C_BAD, false));
            c.addView(iv);
            body.addView(c);
        }

        LinearLayout p = card();
        if (grading) {
            p.addView(tv("正在批改…", 15, C_BRAND, true));
            stageTv = tv(stageLabel(), 13, C_TXT, false);
            stageTv.setPadding(0, dp(8), 0, 0);
            p.addView(stageTv);
            TextView hint = tv("每步都在计时；重试同一张会复用已识别结果，不再重复上传识别。",
                    12, C_SUB, false);
            hint.setPadding(0, dp(10), 0, 0);
            p.addView(hint);
            body.addView(p);
            startTicker();
            return;
        }

        p.addView(tv("这次没批成", 15, C_BAD, true));
        TextView e = tv(gradeErr == null ? "未知错误" : gradeErr, 13, C_TXT, false);
        e.setPadding(0, dp(8), 0, 0);
        p.addView(e);

        TextView again = button("重试这张", C_BRAND, Color.WHITE, true);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-1, -2);
        ap.topMargin = dp(12);
        again.setLayoutParams(ap);
        again.setOnClickListener(v -> retryJob());
        p.addView(again);

        TextView give = button("放弃这张", 0, C_TXT, false);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-1, -2);
        gp.topMargin = dp(8);
        give.setLayoutParams(gp);
        give.setOnClickListener(v -> {
            grading = false;
            gradeErr = null;
            pendingImg = null;
            pendingUri = null;
            // 清掉任务状态，别让下次进来又看到这一条
            new GradeJob(db).clear(db);
            render();
        });
        p.addView(give);
        body.addView(p);
    }

    /** 重试上次那张：复用已识别结果，不重复上传识别。 */
    void retryJob() {
        GradeJob j = GradeJob.load(db);
        File f = j == null ? pendingImg : j.imgFile();
        if (f == null || !f.exists()) {
            toast("原图不在了，请重新拍一张");
            return;
        }
        String uri = j != null ? j.uri : (pendingUri == null ? "" : pendingUri.toString());
        // 复用识别结果：把上次的 recogJson 塞回任务
        GradeJob nj = new GradeJob(db);
        nj.id = "j" + System.currentTimeMillis();
        nj.imgPath = f.getAbsolutePath();
        nj.uri = uri;
        nj.state = "running";
        nj.stage = "正在读取图片…";
        nj.stageStart = System.currentTimeMillis();
        nj.startedAt = System.currentTimeMillis();
        if (j != null && j.recogJson != null && !j.recogJson.isEmpty()) {
            nj.recogJson = j.recogJson;
            nj.recogKey = j.recogKey;
        }
        nj.save(db);

        currentImg = f;
        pendingImg = f;
        pendingUri = Uri.parse(uri);
        grading = true;
        gradeErr = null;
        gradeStage = "正在读取图片…";
        stageBase = gradeStage;
        stageStart = System.currentTimeMillis();
        stopTicker();
        GradeService.start(this, f.getAbsolutePath(), uri, nj.id);
        render();
    }


    static String msg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return (m == null || m.trim().isEmpty()) ? e.getClass().getSimpleName() : m;
    }

    /** 诊断文件实际位置：绝对路径原样显示，其余视为「下载」目录里的文件名。 */
    static String diagPath(String name) {
        if (name == null || name.trim().isEmpty()) return "下载目录里的 grader-diag*.txt";
        if (name.startsWith("/")) return name;
        return "下载/" + name;
    }

    File saveImage(Uri uri) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("打不开这张图片（没有读取权限或文件已不存在）");
        BitmapFactory.decodeStream(in, null, o);
        in.close();
        if (o.outWidth <= 0 || o.outHeight <= 0)
            throw new Exception("图片读取失败：无法解码（格式不支持或文件为空）");

        int maxSide = 1288;
        int sample = 1;
        int longSide = Math.max(o.outWidth, o.outHeight);
        // 先按 2 的幂采样解到不小于 maxSide，再精确缩到 maxSide，保证上传图片尺寸稳定
        while (longSide / (sample * 2) >= maxSide) sample *= 2;

        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        in = getContentResolver().openInputStream(uri);
        Bitmap bm = BitmapFactory.decodeStream(in, null, o2);
        if (in != null) in.close();
        if (bm == null) throw new Exception("图片读取失败：解码返回空");

        // 竖拍照片的像素常常是横的、方向写在 EXIF 里；不转正的话模型看到的图是躺着的
        int deg = exifDegrees(uri);
        if (deg != 0) {
            Matrix m = new Matrix();
            m.postRotate(deg);
            Bitmap rotated = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
            if (rotated != bm) bm.recycle();
            bm = rotated;
        }

        // 长边超过上限就等比缩小，避免大图原样上传拖慢速度、浪费 token
        int bw = bm.getWidth(), bh = bm.getHeight();
        if (Math.max(bw, bh) > maxSide) {
            float scale = maxSide / (float) Math.max(bw, bh);
            int nw = Math.max(1, Math.round(bw * scale));
            int nh = Math.max(1, Math.round(bh * scale));
            Bitmap scaled = Bitmap.createScaledBitmap(bm, nw, nh, true);
            if (scaled != bm) bm.recycle();
            bm = scaled;
        }

        File f = new File(db.pagesDir, "p_" + System.currentTimeMillis() + ".jpg");
        FileOutputStream fos = new FileOutputStream(f);
        try {
            if (!bm.compress(Bitmap.CompressFormat.JPEG, 75, fos))
                throw new Exception("图片保存失败：JPEG 压缩返回失败");
        } finally {
            try { fos.close(); } catch (Exception ignored) { }
        }
        return f;
    }

    /** 读 EXIF 方向，返回需要顺时针旋转的角度（0/90/180/270）。 */
    int exifDegrees(Uri uri) {
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return 0;
            ExifInterface ex = new ExifInterface(in);
            int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            in.close();
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Throwable ignored) { }
        return 0;
    }

    void saveCurrent() {
        if (paper == null) return;
        db.saveRecord(paper);
        // 解析步骤变化时同步更新题目级记录（逐步校验结果要留给评测）
        db.saveQuestionRecords(paper.optString("id"), paper.optJSONArray("questions"));
    }

    String norm(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", "").replace("＝", "=")
                .replace("×", "*").replace("÷", "/")
                .replace("（", "(").replace("）", ")")
                .replace("，", ",").replace("。", "");
        t = t.replace("厘米", "").replace("毫米", "").replace("分米", "").replace("千米", "")
                .replace("元", "").replace("°", "").replace("度", "").replace("米", "");
        return t.toLowerCase();
    }

    void dialog(String title, String msg) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
                .setPositiveButton("知道了", null).show();
    }

    /* ---------------- 历史 ---------------- */

    void renderHistory() {
        List<JSONObject> list = db.listRecords();
        LinearLayout head = card();
        head.addView(tv("拍照记录", 15, C_TXT, true));
        head.addView(tv(list.isEmpty() ? "还没有记录" : "共 " + list.size() + " 份，点开看当时的原卷与勾叉", 12, C_SUB, false));
        body.addView(head);

        for (final JSONObject r : list) {
            LinearLayout c = card();
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            ImageView iv = new ImageView(this);
            iv.setLayoutParams(new LinearLayout.LayoutParams(dp(52), dp(68)));
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(0xFFEDEFF2);
            JSONArray imgs = r.optJSONArray("imgs");
            if (imgs != null && imgs.length() > 0) {
                Bitmap b = decode(new File(imgs.optString(0)), 200);   // 采样解码，别把整张大图读进内存
                if (b != null) iv.setImageBitmap(b);
            }
            row.addView(iv);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1f);
            cp.leftMargin = dp(10);
            col.setLayoutParams(cp);
            col.addView(tv(fmt(r.optLong("ts")), 13, C_TXT, true));
            long ti = r.optLong("tokens_in"), to = r.optLong("tokens_out");
            col.addView(tv(r.optInt("total") + " 题 · " + r.optInt("right") + " 对 · "
                    + r.optInt("wrong") + " 错 · " + r.optInt("unsure") + " 待确认"
                    + (r.optLong("ms_total") > 0 ? " · " + secs(r.optLong("ms_total")) : "")
                    + (ti + to > 0 ? " · " + fmtTok(ti + to) + " tokens" : ""), 11, C_SUB, false));
            row.addView(col);

            row.addView(tv(r.optInt("score") + "%", 16, C_BRAND, true));
            c.addView(row);
            c.setOnClickListener(v -> openRecord(r));
            body.addView(c);
        }
    }

    String fmtTok(long n) {
        if (n < 1000) return String.valueOf(n);
        return String.format(Locale.CHINA, "%.1fk", n / 1000.0);
    }

    String fmt(long ts) {
        return new SimpleDateFormat("MM月dd日 HH:mm", Locale.CHINA).format(new Date(ts));
    }

    /* ---------------- 设置 ---------------- */

    static final String[] PROVIDERS = {
            "MiniMax", "DeepSeek", "阿里云百炼（Qwen）"
    };
    static final String[] BASE_URLS = {
            "https://api.minimax.cn/v1",
            "https://api.deepseek.com/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1"
    };

    void renderSettings() {
        LinearLayout c = card();
        c.addView(tv("模型接口", 15, C_TXT, true));
        c.addView(tv("只支持 MiniMax、DeepSeek、阿里云百炼（Qwen）三家。选服务商、填 Key，点「获取模型列表」，再从下拉里挑模型。", 12, C_SUB, false));
        c.addView(tv("注意：DeepSeek 没有识图模型，识图请用 MiniMax 或 Qwen。", 11, C_WARN, false));
        c.addView(tv("MiniMax 国内地址是 api.minimax.cn；它没有单独的识图模型，识图和判分都选 MiniMax-M4。", 11, C_SUB, false));
        String savedBase = db.apiBase().isEmpty() ? "（未保存）" : db.apiBase();
        String savedKey = db.apiKey().isEmpty() ? "未填" : "已填 " + db.apiKey().length() + " 位";
        c.addView(tv("本机已保存：" + savedBase + " · Key " + savedKey
                + " · 识图 " + db.modelVision() + " · 文本 " + db.modelText(), 11, C_TXT, false));

        // 服务商
        c.addView(label("服务商"));
        final Spinner spProv = new Spinner(this);
        ArrayAdapter<String> adProv = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, PROVIDERS);
        adProv.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spProv.setAdapter(adProv);
        spProv.setLayoutParams(mt(6));
        spProv.setSelection(indexOfBase(db.apiBase()));   // 回显已保存的服务商，而不是永远 MiniMax
        c.addView(spProv);

        // 接口地址
        final EditText base = field("接口地址（选服务商后自动填）", db.apiBase(), false);
        c.addView(base);

        // Key
        final EditText key = field("API Key", db.apiKey(), true);
        c.addView(key);

        // 拉取模型列表
        TextView fetch = button("获取模型列表", 0, C_BRAND, false);
        fetch.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(-1, -2);
        fp.topMargin = dp(10);
        fetch.setLayoutParams(fp);
        c.addView(fetch);

        TextView probeBtn = button("测试 chat 接口（真发一条）", 0, C_BRAND, false);
        probeBtn.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, -2);
        pp.topMargin = dp(8);
        probeBtn.setLayoutParams(pp);
        probeBtn.setOnClickListener(v -> {
            String b2 = base.getText().toString().trim();
            String k2 = key.getText().toString().trim();
            if (b2.isEmpty() || k2.isEmpty()) {
                dialog("还差参数", "接口地址和 Key 都要填，才能测试连通性。");
                return;
            }
            final String m2 = spText.getSelectedItem() == null
                    ? db.modelText() : spText.getSelectedItem().toString();
            toast("正在测试 chat 接口…");
            new Thread(() -> {
                final String rep = Model.probeChat(b2, k2, m2);
                runOnUiThread(() -> dialog("chat 接口测试（模型 " + m2 + "）", rep));
            }).start();
        });
        c.addView(probeBtn);

        // 识图模型 / 文本模型 两个下拉；接口返回的模型列表可能不全，留一个手动输入入口
        c.addView(modelLabel("识图模型（看图识别题目）", true));
        spVision = new Spinner(this);
        adVision = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, new java.util.ArrayList<String>());
        adVision.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spVision.setAdapter(adVision);
        spVision.setLayoutParams(mt(6));
        c.addView(spVision);

        c.addView(modelLabel("文本模型（判分与解题）", false));
        spText = new Spinner(this);
        adText = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, new java.util.ArrayList<String>());
        adText.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spText.setAdapter(adText);
        spText.setLayoutParams(mt(6));
        c.addView(spText);

        // 回填下拉内容：内存没有就用磁盘缓存的列表，再没有就至少有已保存的那个模型
        if (modelIds.isEmpty()) modelIds.addAll(db.modelList());
        for (String m : new String[]{db.modelVision(), db.modelText()}) {
            if (m != null && !m.isEmpty() && !modelIds.contains(m)) modelIds.add(m);
        }
        fillModelSpinners();

        // Spinner 首次布局会回调 onItemSelected(0)；只认真实点击，否则会把已保存的接口地址冲掉
        final boolean[] userPicked = {false};
        spProv.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) userPicked[0] = true;
            return false;
        });
        spProv.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> a, View v, int pos, long id) {
                if (!userPicked[0]) return;
                if (pos < BASE_URLS.length && !BASE_URLS[pos].isEmpty()) {
                    base.setText(BASE_URLS[pos]);
                }
            }
            public void onNothingSelected(AdapterView<?> a) { }
        });

        fetch.setOnClickListener(v -> {
            String b = base.getText().toString().trim();
            String k = key.getText().toString().trim();
            if (b.isEmpty() || k.isEmpty()) {
                dialog("还差参数", "接口地址和 Key 都要填，才能拉取模型列表。");
                return;
            }
            toast("正在获取模型列表…");
            new Thread(() -> {
                java.util.List<String> ids = new java.util.ArrayList<>();
                String err = null;
                try {
                    ids = Model.listModels(b, k);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final java.util.List<String> got = ids;
                final String em = err;
                runOnUiThread(() -> {
                    if (got.isEmpty()) {
                        dialog("获取失败", "没有拉到模型列表。\n\n" + (em == null ? "该服务商可能不支持 /models 接口" : em)
                                + "\n\n可以先保存接口地址与 Key，模型名在下面两个下拉里手动补充。");
                        return;
                    }
                    modelIds.clear();
                    modelIds.addAll(got);
                    db.putModelList(modelIds);
                    fillModelSpinners();
                    toast("共 " + got.size() + " 个模型");
                });
            }).start();
        });

        TextView save = button("保存", C_BRAND, Color.WHITE, true);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = dp(12);
        save.setLayoutParams(sp);
        save.setOnClickListener(v -> {
            String b3 = base.getText().toString().trim();
            String k3 = key.getText().toString().trim();
            String mv = spVision.getSelectedItem() == null ? db.modelVision() : spVision.getSelectedItem().toString();
            String mt2 = spText.getSelectedItem() == null ? db.modelText() : spText.getSelectedItem().toString();
            if (mv == null || mv.isEmpty()) mv = db.modelVision();
            if (mt2 == null || mt2.isEmpty()) mt2 = db.modelText();

            db.put("apiBase", b3);
            db.put("apiKey", k3);
            db.put("modelVision", mv);
            db.put("modelText", mt2);

            // 回读校验：确实写进本机才算保存成功
            boolean okBase = b3.equals(db.apiBase());
            boolean okKey = k3.equals(db.apiKey());
            boolean okVision = mv.equals(db.modelVision());
            boolean okText = mt2.equals(db.modelText());
            boolean ok = okBase && okKey && okVision && okText;
            toast(ok ? "已保存并落盘：识图 " + mv + " / 文本 " + mt2
                    : "保存没写进本机，请重试（接口地址" + (okBase ? "ok" : "失败")
                    + "、Key" + (okKey ? "ok" : "失败") + "）");
            if (ok && db.hasApi()) { tab = 0; render(); }
        });
        c.addView(save);
        body.addView(c);

        // 端侧模型：识别环节可以走手机本地的模型，求解判分仍走云端
        LinearLayout dc = card();
        dc.addView(tv("端侧模型", 15, C_TXT, true));
        dc.addView(tv("端侧模型只承担「识别」这一环，求解与判分仍走云端。"
                + "通道是手机本地的 MCP 服务（127.0.0.1:8765/mcp）；Bearer 需经云端 verify 登记，"
                + "账号 OAuth token 不适用。点「申请设备账号授权」可自助取账号 token 做诊断，token 只存本机。", 12, C_SUB, false));

        dc.addView(label("识别引擎"));
        LinearLayout drow = new LinearLayout(this);
        drow.setOrientation(LinearLayout.HORIZONTAL);
        final String[][] reOpts = {{"cloud", "云端识图"}, {"device", "端侧模型"}};
        for (int i = 0; i < reOpts.length; i++) {
            final String rkey = reOpts[i][0];
            boolean on = rkey.equals(db.recognizer());
            TextView b = button(reOpts[i][1], on ? C_BRAND : 0, on ? Color.WHITE : C_TXT, on);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.topMargin = dp(6);
            if (i < reOpts.length - 1) lp.rightMargin = dp(8);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> { db.setRecognizer(rkey); render(); });
            drow.addView(b);
        }
        dc.addView(drow);

        final EditText dkey = field("端侧 Bearer 密钥（可点上方授权自动获取）", db.deviceMcpKey(), true);
        dc.addView(dkey);

        TextView dauth = button("申请设备账号授权", C_BRAND, Color.WHITE, true);
        LinearLayout.LayoutParams dap = new LinearLayout.LayoutParams(-1, -2);
        dap.topMargin = dp(10);
        dauth.setLayoutParams(dap);
        dauth.setOnClickListener(v -> {
            toast("正在调起系统账号授权…");
            AccountAuth.request(this, (token, detail) -> {
                if (token == null || token.trim().isEmpty()) {
                    dialog("设备账号授权", detail);
                    return;
                }
                db.setDeviceMcpKey(token.trim());
                dkey.setText(token.trim());
                toast("已拿到账号 token，正在验证 8765…");
                new Thread(() -> {
                    String verify = AccountAuth.verify8765(token.trim());
                    try {
                        java.io.File dir = android.os.Environment.getExternalStoragePublicDirectory("Download");
                        java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(dir, "grader-mcp-probe.txt"), true);
                        fw.write("=== " + new java.util.Date() + " ===\n" + detail + "\n" + verify + "\n");
                        fw.close();
                    } catch (Exception ignored) { }
                    final String rep = detail + "\n\n" + verify;
                    runOnUiThread(() -> dialog("8765 MCP 验证", rep));
                }).start();
            });
        });
        dc.addView(dauth);

        TextView dsave = button("保存端侧密钥", 0, C_BRAND, false);
        dsave.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams dsp = new LinearLayout.LayoutParams(-1, -2);
        dsp.topMargin = dp(10);
        dsave.setLayoutParams(dsp);
        dsave.setOnClickListener(v -> {
            db.setDeviceMcpKey(dkey.getText().toString().trim());
            toast("端侧密钥已保存到本机");
        });
        dc.addView(dsave);

        TextView dprobe = button("测试端侧通道", 0, C_BRAND, false);
        dprobe.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams dpp = new LinearLayout.LayoutParams(-1, -2);
        dpp.topMargin = dp(8);
        dprobe.setLayoutParams(dpp);
        dprobe.setOnClickListener(v -> {
            db.setDeviceMcpKey(dkey.getText().toString().trim());
            toast("正在探测端侧通道…");
            new Thread(() -> {
                // 先握手换运行凭证，再探端侧 MCP 通道
                Handshake.probe(this);
                final boolean hs = Handshake.runtimeId != null && !Handshake.runtimeId.isEmpty();
                StringBuilder sb = new StringBuilder();
                sb.append("握手：").append(Handshake.lastDetail);
                sb.append(hs ? "\n已拿到运行凭证" : "\n未拿到运行凭证");
                // 18791 是 ClawX 透传代理（上游 biz-gw.stepos.com/model-proxy），403 来自云端而非本地包名 ACL
                sb.append("\n\n— 本地 HTTP 通道（App 身份）—");
                java.util.List<CapabilityProbe.Result> cap = CapabilityProbe.probeAll(this);
                for (CapabilityProbe.Result r : cap) sb.append("\n").append(r.toString());
                // 完整结果写进诊断日志，弹窗放不下
                try {
                    java.io.File dir = android.os.Environment.getExternalStoragePublicDirectory("Download");
                    java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(dir, "grader-cap-probe.txt"), true);
                    fw.write("=== " + new java.util.Date() + " ===\n");
                    for (CapabilityProbe.Result r : cap) fw.write(r.toString() + "\n");
                    fw.close();
                    if (hs) {
                        java.io.FileWriter fw2 = new java.io.FileWriter(new java.io.File(dir, "grader-auth-probe.txt"), true);
                        fw2.write("=== " + new java.util.Date() + " ===\n");
                        for (AuthProbe.Result r : AuthProbe.probeAll(this)) fw2.write(r.toString() + "\n");
                        fw2.close();
                    }
                } catch (Exception ignored) { }
                final String rep = sb.toString();
                runOnUiThread(() -> dialog("端侧通道", rep));
            }).start();
        });
        dc.addView(dprobe);
        body.addView(dc);

        // 配置备份：同签名覆盖升级不丢配置；卸载重装前导出、装好后导入，不用重填 Key
        LinearLayout cb = card();
        cb.addView(tv("配置备份（含 API Key）", 13, C_TXT, true));
        TextView cbh = tv("配置只保存在本机。同签名覆盖安装不会丢；卸载重装前先导出到文件，装好后导入即可，不用重填 Key。卸载时若系统问「保留应用数据」请选保留。", 11, C_SUB, false);
        cbh.setPadding(0, dp(4), 0, 0);
        cb.addView(cbh);
        TextView exBtn = button("导出配置到文件", 0, C_BRAND, false);
        exBtn.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams exp = new LinearLayout.LayoutParams(-1, -2);
        exp.topMargin = dp(10);
        exBtn.setLayoutParams(exp);
        exBtn.setOnClickListener(v -> {
            if (db.apiKey().isEmpty() && db.apiBase().isEmpty()) {
                dialog("还没有配置", "先填写并保存接口地址与 Key，再导出。");
                return;
            }
            try {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, "grader-config.json");
                startActivityForResult(i, REQ_EXPORT);
            } catch (Exception e) {
                dialog("导出失败", msg(e));
            }
        });
        cb.addView(exBtn);
        TextView imBtn = button("从文件导入配置", 0, C_BRAND, false);
        imBtn.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams imp = new LinearLayout.LayoutParams(-1, -2);
        imp.topMargin = dp(8);
        imBtn.setLayoutParams(imp);
        imBtn.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_IMPORT);
            } catch (Exception e) {
                dialog("导入失败", msg(e));
            }
        });
        cb.addView(imBtn);
        body.addView(cb);

        LinearLayout cv = card();
        cv.addView(tv("版本", 13, C_SUB, true));
        cv.addView(tv("拍照阅卷 v0.8.0 · 结果页只在原图上标注", 13, C_TXT, false));
        body.addView(cv);

        LinearLayout cd = card();
        cd.addView(tv("本机存储自检", 13, C_TXT, true));
        TextView diagTv = tv(db.diag(), 11, C_SUB, false);
        diagTv.setPadding(0, dp(6), 0, 0);
        cd.addView(diagTv);
        TextView tbtn = button("写盘自检（写一条再读回）", 0, C_BRAND, false);
        tbtn.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
        tp.topMargin = dp(10);
        tbtn.setLayoutParams(tp);
        tbtn.setOnClickListener(v -> {
            String r = db.writeTest();
            diagTv.setText(db.diag());
            dialog("写盘自检", r + "\n\n关掉后台再打开本页，看「启动第 N 次」有没有加 1。");
        });
        cd.addView(tbtn);

        TextView exportBtn = button("导出诊断到「下载」", 0, C_BRAND, false);
        exportBtn.setBackground(bg(C_CARD, C_BRAND, 10));
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(-1, -2);
        ep.topMargin = dp(8);
        exportBtn.setLayoutParams(ep);
        exportBtn.setOnClickListener(v -> {
            try {
                String name = Diag.dump(this, db);
                toast(name == null ? "导出失败：没有可写的目录" : "已写入 " + diagPath(name));
            } catch (Throwable e) {
                toast("导出失败：" + msg(e));
            }
        });
        cd.addView(exportBtn);
        body.addView(cd);

        LinearLayout c2 = card();
        c2.addView(tv("说明", 13, C_TXT, true));
        String[] notes = {
                "识别不出、接口报错时直接提示失败，不给任何替代结果。",
                "对错画在原照片上：对的绿勾、错的红圈，错题旁有「解析」。",
                "解析页是纯文字：上面题干，下面一步步行解题。",
                "每份卷子自动留一条记录，原图和结果都在本机。",
                "批改耗时和 token 用量写在结果页底部；识别引擎（云端 / 端侧）在设置里切换。",
                "Key 只存在这台手机上。"
        };
        for (String n : notes) {
            TextView t = tv("· " + n, 12, C_SUB, false);
            t.setPadding(0, dp(6), 0, 0);
            c2.addView(t);
        }
        body.addView(c2);
    }

    TextView label(String s) {
        TextView t = tv(s, 12, C_SUB, true);
        t.setPadding(0, dp(12), 0, 0);
        return t;
    }

    /** 模型下拉的标题行：左边标题，右边「手动输入」入口。 */
    LinearLayout modelLabel(String s, final boolean vision) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(s);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(title);
        TextView add = tv("手动输入", 12, C_BRAND, true);
        add.setPadding(dp(8), dp(12), 0, 0);
        add.setOnClickListener(v -> addCustomModel(vision));
        row.addView(add);
        return row;
    }

    /** 模型列表里没有的名字（例如 MiniMax 接口下的 DeepSeek-Flash）手动补充并选中。 */
    void addCustomModel(final boolean vision) {
        final EditText input = field("模型名，例如 DeepSeek-Flash", "", false);
        new AlertDialog.Builder(this)
                .setTitle(vision ? "手动输入识图模型" : "手动输入文本模型")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("使用", (d, w) -> {
                    String m = input.getText().toString().trim();
                    if (m.isEmpty()) {
                        toast("模型名不能为空");
                        return;
                    }
                    if (!modelIds.contains(m)) modelIds.add(m);
                    fillModelSpinners();
                    int idx = modelIds.indexOf(m);
                    if (idx >= 0) (vision ? spVision : spText).setSelection(idx);
                })
                .show();
    }

    LinearLayout.LayoutParams mt(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(top);
        return p;
    }

    void fillModelSpinners() {
        if (adVision == null) return;
        adVision.clear();
        adVision.addAll(modelIds);
        adVision.notifyDataSetChanged();
        adText.clear();
        adText.addAll(modelIds);
        adText.notifyDataSetChanged();

        int vi = indexOfLike(db.modelVision(), new String[]{"vl", "vision", "m4", "seed"});
        int ti = indexOfLike(db.modelText(), new String[]{"m4", "max", "pro", "chat"});
        if (vi >= 0) spVision.setSelection(vi);
        if (ti >= 0) spText.setSelection(ti);
    }

    /** 按已保存的接口地址反查服务商下标；对不上时回到第一家，避免选中不存在的项。 */
    int indexOfBase(String base) {
        if (base == null || base.isEmpty()) return 0;
        for (int i = 0; i < BASE_URLS.length; i++) {
            if (!BASE_URLS[i].isEmpty() && BASE_URLS[i].equalsIgnoreCase(base)) return i;
        }
        return 0;
    }

    @Override
    public void onBackPressed() {
        if (explaining) { explainQi = -1; explaining = false; render(); return; }
        if (paper != null && tab == 0) {
            paper = null; currentImg = null; shownPaper = null; shownBmp = null;
            render();
            return;
        }
        if (tab != 0) { tab = 0; render(); return; }
        super.onBackPressed();
    }

    int indexOfLike(String cur, String[] keys) {
        for (int i = 0; i < modelIds.size(); i++) {
            if (modelIds.get(i).equalsIgnoreCase(cur)) return i;
        }
        for (String k : keys) {
            for (int i = 0; i < modelIds.size(); i++) {
                if (modelIds.get(i).toLowerCase().contains(k)) return i;
            }
        }
        return modelIds.isEmpty() ? -1 : 0;
    }

    EditText field(String hint, String value, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(13);
        e.setBackground(bg(0xFFFAFBFC, C_LINE, 8));
        e.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(8);
        e.setLayoutParams(p);
        if (password) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }
}
