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
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

    static final int REQ_CAP = 11, REQ_PICK = 12;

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

    // 批改进度状态（选了图立刻显示图 + 进度，失败保留图并给原因）
    boolean grading = false;
    String gradeStage = "";
    String gradeErr = null;
    File pendingImg = null;
    Uri pendingUri = null;
    TextView stageTv = null;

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
        migrateBase();
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 99);
        }
        buildUi();
        render();
        try { Diag.dump(this, db); } catch (Exception ignored) { }
    }

    /** 旧版本把 MiniMax 地址写死成已停用的 api.minimax.chat，启动时自动纠正为国内地址。 */
    void migrateBase() {
        String b = db.apiBase();
        if (b == null || b.isEmpty()) return;
        String low = b.toLowerCase();
        // MiniMax 官方国内地址是 api.minimax.cn，旧版写死过已停用/无法解析的域名
        if (low.contains("minimax") && !low.contains("api.minimax.cn")) {
            db.put("apiBase", "https://api.minimax.cn/v1");
        }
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

        File f = currentImg;
        if (f == null) {
            JSONArray imgs = paper.optJSONArray("imgs");
            if (imgs != null && imgs.length() > 0) f = new File(imgs.optString(0));
        }
        Bitmap bm = f != null && f.exists() ? BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
        if (bm == null) {
            toast("原图丢失");
            paper = null;
            render();
            return;
        }
        overlay.setPaper(bm, paper);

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
        back.setOnClickListener(v -> { paper = null; currentImg = null; render(); });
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
        TextView stem = tv(q.optString("stem"), 16, C_TXT, false);
        stem.setPadding(0, dp(8), 0, 0);
        c1.addView(stem);
        body.addView(c1);

        LinearLayout c2 = card();
        c2.addView(tv("解题步骤", 14, C_TXT, true));

        JSONArray steps = q.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            c2.addView(tv("正在生成解题步骤…", 13, C_SUB, false));
            body.addView(c2);
            if (!busy) generateSteps(q);
            return;
        }

        int shown = q.optInt("showSteps", 1);
        int visible = 0;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) continue;
            if ("false".equals(String.valueOf(s.opt("verified")))) continue; // 校验未过不展示
            if (visible >= shown) break;
            c2.addView(stepRow(visible + 1, s.optString("desc"), s.optString("expr"), s.optString("result")));
            visible++;
        }

        int totalOk = 0;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s != null && !"false".equals(String.valueOf(s.opt("verified")))) totalOk++;
        }
        int hidden = steps.length() - totalOk;
        if (hidden > 0) {
            TextView h = tv("有 " + hidden + " 步未通过复算校验，已隐藏", 11, C_WARN, false);
            h.setPadding(0, dp(8), 0, 0);
            c2.addView(h);
        }

        if (visible < totalOk) {
            TextView more = button("下一步（还有 " + (totalOk - visible) + " 步）", C_BRAND, Color.WHITE, true);
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2);
            mp.topMargin = dp(10);
            more.setLayoutParams(mp);
            more.setOnClickListener(v -> {
                try { q.put("showSteps", shown + 1); } catch (Exception ignored) { }
                render();
            });
            c2.addView(more);
        } else {
            TextView done = tv("已展示全部 " + totalOk + " 步", 12, C_SUB, false);
            done.setPadding(0, dp(8), 0, 0);
            c2.addView(done);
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
        if (!expr.isEmpty()) col.addView(tv(expr + (result.isEmpty() ? "" : " = " + result), 13, C_SUB, false));
        row.addView(col);
        return row;
    }

    void generateSteps(final JSONObject q) {
        if (!db.hasApi()) { toast("未配置模型"); return; }
        busy = true;
        new Thread(() -> {
            String err = null;
            JSONArray steps = null;
            try {
                steps = Model.explain(db, q, q.optString("ref_answer"));
                if (steps != null) {
                    for (int i = 0; i < steps.length(); i++) {
                        JSONObject s = steps.getJSONObject(i);
                        Boolean ok = Model.verify(s.optString("expr"), s.optString("result"));
                        s.put("verified", ok == null ? "unknown" : String.valueOf(ok));
                    }
                }
            } catch (Exception e) {
                err = e.getMessage();
            }
            final JSONArray st = steps;
            final String em = err;
            runOnUiThread(() -> {
                busy = false;
                if (st == null || st.length() == 0) {
                    new AlertDialog.Builder(this)
                            .setTitle("解析失败")
                            .setMessage("没能生成解题步骤：\n" + (em == null ? "模型没有返回步骤" : em))
                            .setPositiveButton("知道了", null)
                            .show();
                    return;
                }
                try {
                    q.put("steps", st);
                    q.put("showSteps", 1);
                    saveCurrent();
                } catch (Exception ignored) { }
                render();
            });
        }).start();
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
        Uri uri = req == REQ_CAP ? captureUri : (data == null ? null : data.getData());
        if (uri == null) { toast("没有拿到图片"); return; }
        startGrade(uri);
    }

    /** 进入批改：立刻切到进度页，先显示照片，再逐步报阶段。 */
    void startGrade(Uri uri) {
        if (grading) { toast("正在批改，请稍等"); return; }
        pendingUri = uri;
        pendingImg = null;
        gradeErr = null;
        gradeStage = "正在读取图片…";
        grading = true;
        stageTv = null;
        paper = null;
        tab = 0;
        render();
        new Thread(() -> grade(uri)).start();
    }

    /** 后台线程更新阶段文案，只改文字，不整页重绘。 */
    void setStage(final String s) {
        runOnUiThread(() -> {
            gradeStage = s;
            if (stageTv != null) stageTv.setText(s);
        });
    }

    void showPendingImg(final File f) {
        runOnUiThread(() -> {
            pendingImg = f;
            if (grading) render();
        });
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
            stageTv = tv(gradeStage, 13, C_TXT, false);
            stageTv.setPadding(0, dp(8), 0, 0);
            p.addView(stageTv);
            TextView hint = tv("识别题目和独立求解要花几十秒到两分钟，请停在这一页不要退出。",
                    12, C_SUB, false);
            hint.setPadding(0, dp(10), 0, 0);
            p.addView(hint);
            body.addView(p);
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
        again.setOnClickListener(v -> {
            if (pendingUri != null) startGrade(pendingUri);
        });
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
            render();
        });
        p.addView(give);
        body.addView(p);
    }

    void grade(Uri uri) {
        String err = null;
        JSONObject rec = null;
        Model.resetUsage();
        try {
            File img = saveImage(uri);
            currentImg = img;
            showPendingImg(img);
            setStage("照片已读取，正在上传识别题目…");

            JSONArray recog = Model.recognize(db, img);
            if (recog == null || recog.length() == 0)
                throw new Exception("没有识别出题目：模型对这张图没有返回任何题目");

            setStage("已识别 " + recog.length() + " 道题，正在独立求解标准答案…");

            // 独立求解（不看学生答案）
            JSONArray solved = Model.solve(db, recog);
            Map<Integer, String> refs = new HashMap<>();
            for (int i = 0; i < solved.length(); i++) {
                JSONObject a = solved.optJSONObject(i);
                if (a != null) refs.put(a.optInt("no"), a.optString("answer"));
            }

            JSONArray qs = new JSONArray();
            int right = 0, wrong = 0, unsure = 0;

            // 第一步：本地归一化比对，能不用模型的就不用
            java.util.List<JSONObject> pending = new java.util.ArrayList<>();
            JSONArray judgeReq = new JSONArray();
            for (int i = 0; i < recog.length(); i++) {
                JSONObject s = recog.optJSONObject(i);
                if (s == null) continue;
                String ref = refs.containsKey(s.optInt("no")) ? refs.get(s.optInt("no")) : "";
                String sa = s.optString("student_answer", "");

                JSONObject q = new JSONObject();
                q.put("no", s.optInt("no"));
                q.put("stem", s.optString("stem"));
                q.put("student_answer", sa);
                q.put("type", s.optString("type"));
                q.put("ref_answer", ref);
                q.put("box", s.optJSONObject("box"));
                q.put("showSteps", 0);

                if (ref == null || ref.trim().isEmpty()) {
                    q.put("verdict", "unsure");
                    q.put("confidence", 0.3);
                    q.put("error_type", "");
                    q.put("reason", "未能独立求解，无法判定");
                    unsure++;
                    qs.put(q);
                    continue;
                }
                if (norm(sa).equals(norm(ref))) {
                    q.put("verdict", "right");
                    q.put("confidence", 0.99);
                    q.put("error_type", "");
                    q.put("reason", "与标准答案一致");
                    right++;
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
                setStage("有 " + pending.size() + " 题答案不一致，一次性交模型裁决…");
                JSONObject judged = Model.judgeBatch(db, judgeReq);
                for (JSONObject q : pending) {
                    JSONObject jr = judged.optJSONObject(String.valueOf(q.optInt("no")));
                    String verdict = jr == null ? "unsure" : jr.optString("verdict", "unsure");
                    if (!"right".equals(verdict) && !"wrong".equals(verdict)) verdict = "unsure";
                    double conf = jr == null ? 0 : jr.optDouble("confidence", 0.7);
                    if (conf < 0.7) verdict = "unsure";
                    q.put("verdict", verdict);
                    q.put("confidence", conf);
                    q.put("error_type", jr == null ? "" : jr.optString("error_type", ""));
                    q.put("reason", jr == null ? "模型没有返回这道题的判定" : jr.optString("reason", ""));
                    if ("right".equals(verdict)) right++;
                    else if ("wrong".equals(verdict)) wrong++;
                    else unsure++;
                }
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
            rec.put("questions", qs);
            rec.put("model_vision", db.modelVision());
            rec.put("model_text", db.modelText());
            rec.put("tokens_in", Model.usageIn());
            rec.put("tokens_out", Model.usageOut());
        } catch (Exception e) {
            err = e.getMessage();
        }

        final JSONObject r = rec;
        final String em = err;
        runOnUiThread(() -> {
            grading = false;
            stageTv = null;
            if (r == null) {
                gradeErr = (em == null ? "未知错误" : em);
                tab = 0;
                render();
                try { Diag.dump(this, db); } catch (Exception ignored) { }   // 失败即写诊断，含网络日志
                return;
            }
            gradeErr = null;
            pendingImg = null;
            pendingUri = null;
            if (!db.saveRecord(r)) {
                dialog("保存失败", "识别成功但记录没有写进本机，请检查存储空间。");
                return;
            }
            paper = r;
            tab = 0;
            render();
        });
    }

    File saveImage(Uri uri) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        InputStream in = getContentResolver().openInputStream(uri);
        BitmapFactory.decodeStream(in, null, o);
        if (in != null) in.close();

        int sample = 1;
        while (o.outWidth / (sample * 2) > 1288 || o.outHeight / (sample * 2) > 1288) sample *= 2;

        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        in = getContentResolver().openInputStream(uri);
        Bitmap bm = BitmapFactory.decodeStream(in, null, o2);
        if (in != null) in.close();
        if (bm == null) throw new Exception("图片读取失败");

        File f = new File(db.pagesDir, "p_" + System.currentTimeMillis() + ".jpg");
        FileOutputStream fos = new FileOutputStream(f);
        bm.compress(Bitmap.CompressFormat.JPEG, 75, fos);
        fos.close();
        return f;
    }

    void saveCurrent() {
        if (paper != null) db.saveRecord(paper);
    }

    String norm(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", "").replace("＝", "=")
                .replace("×", "*").replace("÷", "/")
                .replace("（", "(").replace("）", ")")
                .replace("，", ",").replace("。", "");
        t = t.replace("元", "").replace("°", "").replace("度", "").replace("米", "").replace("厘米", "");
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
                Bitmap b = BitmapFactory.decodeFile(imgs.optString(0));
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
                    + (ti + to > 0 ? " · " + fmtTok(ti + to) + " tokens" : ""), 11, C_SUB, false));
            row.addView(col);

            row.addView(tv(r.optInt("score") + " 分", 16, C_BRAND, true));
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
            "MiniMax", "阿里云百炼（通义）", "智谱 GLM", "DeepSeek",
            "火山方舟（豆包）", "月之暗面 Kimi", "阶跃星辰 Step", "自定义"
    };
    static final String[] BASE_URLS = {
            "https://api.minimax.cn/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://open.bigmodel.cn/api/paas/v4",
            "https://api.deepseek.com/v1",
            "https://ark.cn-beijing.volces.com/api/v3",
            "https://api.moonshot.cn/v1",
            "https://api.stepfun.com/v1",
            ""
    };

    void renderSettings() {
        LinearLayout c = card();
        c.addView(tv("模型接口", 15, C_TXT, true));
        c.addView(tv("选服务商、填 Key，点「获取模型列表」，再从下拉里挑模型。", 12, C_SUB, false));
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

        // 识图模型 / 文本模型 两个下拉
        c.addView(label("识图模型（看图识别题目）"));
        spVision = new Spinner(this);
        adVision = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, new java.util.ArrayList<String>());
        adVision.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spVision.setAdapter(adVision);
        spVision.setLayoutParams(mt(6));
        c.addView(spVision);

        c.addView(label("文本模型（判分与解题）"));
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

        spProv.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> a, View v, int pos, long id) {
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

        LinearLayout cv = card();
        cv.addView(tv("版本", 13, C_SUB, true));
        cv.addView(tv("拍照阅卷 v0.7.0 · 结果页只在原图上标注", 13, C_TXT, false));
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
        body.addView(cd);

        LinearLayout c2 = card();
        c2.addView(tv("说明", 13, C_TXT, true));
        String[] notes = {
                "识别不出、接口报错时直接提示失败，不给任何替代结果。",
                "对错画在原照片上：对的绿勾、错的红圈，错题旁有「解析」。",
                "解析页是纯文字：上面题干，下面一步步行解题。",
                "每份卷子自动留一条记录，原图和结果都在本机。",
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
