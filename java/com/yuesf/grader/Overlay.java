package com.yuesf.grader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 在原照片上绘制勾、叉与「解析」按钮，支持双指缩放与拖动。 */
public class Overlay extends View {

    public interface Listener {
        void onExplain(int qIndex);
    }

    static class Mark {
        RectF box;      // 归一化框（整题）
        RectF answer;   // 归一化框（学生手写答案那一小块），没有则 null
        String verdict; // right / wrong / unsure
        boolean unanswered; // 学生没作答（与「看不清待确认」区分）
        int index;      // 在 questions 中的下标
    }

    private Bitmap bmp;
    private final List<Mark> marks = new ArrayList<>();
    private final List<RectF> buttons = new ArrayList<>();
    private final List<Integer> buttonIndex = new ArrayList<>();

    private float baseScale = 1f, userScale = 1f, panX = 0, panY = 0;
    private boolean showMarks = true;

    private final Paint pBmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint pOk = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBad = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pUnk = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pUnanswered = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBtnBg = new Paint(Paint.ANTI_ALIAS_FLAG);

    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;
    private Listener listener;

    public Overlay(Context c) {
        super(c);
        float d = getResources().getDisplayMetrics().density;
        pOk.setColor(0xFF12A150);
        pOk.setStyle(Paint.Style.STROKE);
        pOk.setStrokeWidth(3.5f * d);
        pOk.setStrokeCap(Paint.Cap.ROUND);
        pOk.setAlpha(235);

        pBad.setColor(0xFFE5484D);
        pBad.setStyle(Paint.Style.STROKE);
        pBad.setStrokeWidth(3.5f * d);
        pBad.setStrokeCap(Paint.Cap.ROUND);
        pBad.setAlpha(235);

        pUnk.setColor(0xFF9CA3AF);
        pUnk.setStyle(Paint.Style.STROKE);
        pUnk.setStrokeWidth(3f * d);

        // 未作答：橙色虚线，和「看不清待确认」的灰色区分开
        pUnanswered.setColor(0xFFFF8A1F);
        pUnanswered.setStyle(Paint.Style.STROKE);
        pUnanswered.setStrokeWidth(3f * d);

        pText.setColor(Color.WHITE);
        pText.setTextSize(11.5f * d);
        pText.setTextAlign(Paint.Align.CENTER);

        pBtnBg.setColor(0xEE1F2A37);

        scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector det) {
                userScale *= det.getScaleFactor();
                userScale = Math.max(0.8f, Math.min(6f, userScale));
                invalidate();
                return true;
            }
        });

        gestureDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) { return true; }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (e1 != null && e1.getPointerCount() > 1) return false;
                panX -= dx;
                panY -= dy;
                invalidate();
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                float d = getResources().getDisplayMetrics().density;
                for (int i = 0; i < buttons.size(); i++) {
                    RectF r = buttons.get(i);
                    // 按钮本体 40x22dp，热区放大到约 52x44dp
                    RectF hit = new RectF(r.left - 6 * d, r.top - 11 * d, r.right + 6 * d, r.bottom + 11 * d);
                    if (hit.contains(e.getX(), e.getY())) {
                        if (listener != null) listener.onExplain(buttonIndex.get(i));
                        return true;
                    }
                }
                return false;
            }
        });
    }

    public void setListener(Listener l) { this.listener = l; }

    public void setShowMarks(boolean b) { showMarks = b; invalidate(); }

    public void setPaper(Bitmap bitmap, JSONObject paper) {
        this.bmp = bitmap;
        marks.clear();
        buttons.clear();
        buttonIndex.clear();
        userScale = 1f;
        panX = 0;
        panY = 0;

        JSONArray qs = paper == null ? null : paper.optJSONArray("questions");
        if (qs != null) {
            for (int i = 0; i < qs.length(); i++) {
                JSONObject q = qs.optJSONObject(i);
                if (q == null) continue;
                JSONObject b = q.optJSONObject("box");
                if (b == null) continue;
                // 定位失败的题不画标记：位置不可信，画上去会误导
                if (q.optBoolean("locate_failed", false)) continue;
                Mark m = new Mark();
                m.box = new RectF((float) b.optDouble("x"), (float) b.optDouble("y"),
                        (float) (b.optDouble("x") + b.optDouble("w")),
                        (float) (b.optDouble("y") + b.optDouble("h")));
                if (m.box.width() <= 0 || m.box.width() > 1 || m.box.left < -0.01 || m.box.top < -0.01) continue;
                // 答案框：勾叉优先画在这里（学生填写答案的位置），没有就退回整题框
                JSONObject ab = q.optJSONObject("answer_box");
                if (ab != null) {
                    RectF a = new RectF((float) ab.optDouble("x"), (float) ab.optDouble("y"),
                            (float) (ab.optDouble("x") + ab.optDouble("w")),
                            (float) (ab.optDouble("y") + ab.optDouble("h")));
                    if (a.width() > 0 && a.width() <= 1 && a.left >= -0.01 && a.top >= -0.01
                            && a.left >= m.box.left - 0.01 && a.right <= m.box.right + 0.01) {
                        m.answer = a;
                    }
                }
                m.verdict = q.optString("verdict", "unsure");
                m.unanswered = q.optBoolean("unanswered", false);
                m.index = i;
                marks.add(m);
            }
        }
        computeBase();
        requestLayout();
        invalidate();
    }

    /** 按当前视图尺寸算「整页刚好放得下」的基准缩放。 */
    private void computeBase() {
        if (bmp == null || bmp.getWidth() <= 0 || getWidth() <= 0 || getHeight() <= 0) return;
        float sw = (float) getWidth() / bmp.getWidth();
        float sh = (float) getHeight() / bmp.getHeight();
        baseScale = Math.min(sw, sh);
        if (baseScale <= 0 || Float.isNaN(baseScale)) baseScale = 1f;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        computeBase();
    }

    float scale() { return baseScale * userScale; }

    float originX() {
        if (bmp == null) return 0;
        return (getWidth() - bmp.getWidth() * scale()) / 2f + panX;
    }

    float originY() {
        if (bmp == null) return 0;
        return (getHeight() - bmp.getHeight() * scale()) / 2f + panY;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bmp == null) return;
        if (baseScale <= 0f || Float.isNaN(baseScale)) computeBase();
        float s = scale();
        float ox = originX(), oy = originY();
        canvas.drawBitmap(bmp, null, new RectF(ox, oy, ox + bmp.getWidth() * s, oy + bmp.getHeight() * s), pBmp);

        buttons.clear();
        buttonIndex.clear();
        if (!showMarks) return;   // 隐藏标记时热区也一起失效

        float d = getResources().getDisplayMetrics().density;
        float bw = bmp.getWidth() * s, bh = bmp.getHeight() * s;

        for (Mark m : marks) {
            float l = ox + m.box.left * bw;
            float t = oy + m.box.top * bh;
            float w = m.box.width() * bw;
            float h = m.box.height() * bh;
            RectF boxRect = new RectF(l, t, l + w, t + h);
            // 勾叉画在答案位置：有 answer_box 用它，否则退回整题框
            RectF markRect = boxRect;
            if (m.answer != null) {
                markRect = new RectF(ox + m.answer.left * bw, oy + m.answer.top * bh,
                        ox + m.answer.right * bw, oy + m.answer.bottom * bh);
                // 答案框可能很小（一个数字），给个最小可视化尺寸，中心不变
                float mw = Math.max(markRect.width(), 14 * d);
                float mh = Math.max(markRect.height(), 14 * d);
                markRect.set(markRect.centerX() - mw / 2, markRect.centerY() - mh / 2,
                        markRect.centerX() + mw / 2, markRect.centerY() + mh / 2);
            }

            if ("right".equals(m.verdict)) {
                // 绿勾：画在答案框上（学生填写答案处），大小随标记框
                float size = Math.max(20 * d, Math.min(48 * d, markRect.height() * 0.9f));
                float cx = markRect.centerX();
                float cy = markRect.centerY();
                float q = size * 0.30f;
                Path p = new Path();
                p.moveTo(cx - q, cy);
                p.lineTo(cx - q * 0.15f, cy + q * 0.85f);
                p.lineTo(cx + q * 1.15f, cy - q * 0.95f);
                canvas.drawPath(p, pOk);
            } else if ("wrong".equals(m.verdict)) {
                // 红圈：圈住答案（学生填写的位置），像老师改卷
                RectF r = new RectF(markRect);
                r.inset(-4 * d, -3 * d);
                canvas.drawOval(r, pBad);

                float btnW = 40 * d, btnH = 22 * d;
                float bx = Math.min(boxRect.right + 4 * d, ox + bw - btnW - 2);
                float by = boxRect.top + h / 2f - btnH / 2f;
                if (w > bw * 0.7f) {
                    bx = boxRect.right - btnW - 4 * d;
                }
                RectF btn = new RectF(bx, by, bx + btnW, by + btnH);
                canvas.drawRoundRect(btn, 11 * d, 11 * d, pBtnBg);
                canvas.drawText("解析", btn.centerX(), by + btnH * 0.7f, pText);
                buttons.add(btn);
                buttonIndex.add(m.index);
            } else if (m.unanswered) {
                // 没做的题：橙色虚线圈 + 「未做」小标，一眼看出哪里空着
                Paint dash = new Paint(pUnanswered);
                dash.setStyle(Paint.Style.STROKE);
                dash.setPathEffect(new android.graphics.DashPathEffect(new float[]{6 * d, 5 * d}, 0));
                canvas.drawRoundRect(new RectF(boxRect), 8 * d, 8 * d, dash);
                Paint tag = new Paint(pText);
                tag.setColor(0xFFFF8A1F);
                tag.setTextSize(9 * d);
                canvas.drawText("未做", boxRect.centerX(), Math.max(boxRect.top - 3 * d, oy + 10 * d), tag);
            } else {
                // 待确认：灰虚线圈
                Paint dash = new Paint(pUnk);
                dash.setStyle(Paint.Style.STROKE);
                dash.setPathEffect(new android.graphics.DashPathEffect(new float[]{6 * d, 5 * d}, 0));
                canvas.drawRoundRect(new RectF(boxRect), 8 * d, 8 * d, dash);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        gestureDetector.onTouchEvent(e);
        return true;
    }
}
