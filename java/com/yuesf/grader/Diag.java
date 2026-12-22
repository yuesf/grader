package com.yuesf.grader;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 诊断快照：每次启动把配置状态写到“下载”目录的 grader-diag.txt。
 * 用 MediaStore 写公共目录，清应用数据也删不掉，方便定位“配置丢失”到底发生在哪一层。
 */
public class Diag {

    static final String NAME = "grader-diag.txt";

    /** 每次写诊断，返回实际落盘的文件名（完整路径或「下载」目录下的文件名），写失败返回 null。 */
    public static String dump(Context c, Store db) {
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
        sb.append("时间：").append(f.format(new Date())).append("\n");
        sb.append("版本：").append(versionOf(c)).append("\n");
        sb.append("启动次数：").append(db.launchCount()).append("\n");
        sb.append("apiBase：").append(db.apiBase()).append("\n");
        sb.append("apiKey 长度：").append(db.apiKey().length()).append("\n");
        sb.append("识图模型：").append(db.modelVision()).append("\n");
        sb.append("文本模型：").append(db.modelText()).append("\n");
        sb.append("配置文件：").append(fileInfo(new File(c.getFilesDir(), "config.json"))).append("\n");
        sb.append("备份文件：").append(fileInfo(new File(c.getFilesDir(), "config_backup.json"))).append("\n");
        sb.append("prefs 文件：").append(fileInfo(new File(c.getFilesDir().getParentFile(),
                "shared_prefs/grader.xml"))).append("\n");
        java.util.List<JSONObject> recs = db.listRecords();
        sb.append("历史记录：").append(recs.size()).append(" 条\n");
        // 最近三次批改的逐题摘要：用来对比「同一张卷子结果漂移」与「逐题判定」
        int showN = Math.min(3, recs.size());
        for (int r = 0; r < showN; r++) {
            JSONObject rec = recs.get(r);
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(new Date(rec.optLong("ts")));
            sb.append("--- 第").append(r + 1).append("近一次批改（").append(ts).append("） ---\n");
            sb.append("题数=").append(rec.optInt("total")).append(" 对=").append(rec.optInt("right"))
                    .append(" 错=").append(rec.optInt("wrong")).append(" 待确认=").append(rec.optInt("unsure"))
                    .append(" 提示词=").append(rec.optString("prompt_version", ""))
                    .append(" 识别校验=").append(rec.optString("recognize_check", "")).append("\n");
            JSONArray qs = rec.optJSONArray("questions");
            if (qs != null) {
                for (int i = 0; i < qs.length(); i++) {
                    JSONObject q = qs.optJSONObject(i);
                    if (q == null) continue;
                    sb.append("[").append(q.optInt("no"))
                            .append("] ").append(q.optString("group", ""))
                            .append(" | ").append(q.optString("stem", ""))
                            .append(" | 作答=").append(q.optString("student_answer", ""))
                            .append(" | 答案=").append(q.optString("ref_answer", ""))
                            .append(" | ").append(q.optString("verdict", ""))
                            .append(q.optBoolean("unanswered", false) ? " [未作答]" : "")
                            .append("\n");
                }
            }
        }
        sb.append("--- 摘要结束 ---\n");
        try {
            File nf = new File(c.getFilesDir(), "net.log");
            if (nf.exists() && nf.length() > 0) {
                // 不用 java.nio.file.Files：它是 API 26 才有的，minSdk 24 上会 NoClassDefFoundError
                String all = Store.read(nf);
                String tail = all.length() > 4000 ? all.substring(all.length() - 4000) : all;
                sb.append("--- 网络日志（最近）---\n").append(tail).append("\n");
            }
        } catch (Throwable ignored) { }
        sb.append("filesDir：").append(c.getFilesDir().getAbsolutePath()).append("\n");
        sb.append("外部目录：").append(String.valueOf(c.getExternalFilesDir(null))).append("\n");
        return write(c, sb.toString());
    }

    static String versionOf(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    static String fileInfo(File f) {
        if (f == null) return "null";
        if (!f.exists()) return "不存在";
        return f.length() + " 字节，修改于 "
                + new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(new Date(f.lastModified()));
    }

    static String write(Context c, String text) {
        byte[] data = text.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        ContentResolver cr = c.getContentResolver();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                Uri target = null;
                // 只复用本应用自己的行。别的应用（例如旧版本）占了 grader-diag.txt 时，
                // MediaStore 会把新文件自动改名成 grader-diag (1).txt，不能把它当成本应用的。
                Cursor cur = cr.query(collection, new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.OWNER_PACKAGE_NAME + "=? AND "
                                + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                        new String[]{c.getPackageName(), "grader-diag%.txt"},
                        MediaStore.MediaColumns._ID + " DESC");
                if (cur != null) {
                    if (cur.moveToFirst()) target = ContentUris.withAppendedId(collection, cur.getLong(0));
                    cur.close();
                }
                if (target == null) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, NAME);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    target = cr.insert(collection, cv);
                }
                if (target == null) return null;
                String shown = displayName(cr, target);
                OutputStream os = cr.openOutputStream(target, "wt");
                if (os != null) {
                    os.write(data);
                    os.flush();
                    os.close();
                }
                return shown == null ? NAME : shown;
            }
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) dir.mkdirs();
            FileOutputStream fos = new FileOutputStream(new File(dir, NAME));
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
            fos.close();
            return NAME;
        } catch (Exception ignored) {
        }
        // 兜底：应用外部目录再写一份
        try {
            File d = c.getExternalFilesDir(null);
            if (d != null) {
                if (!d.exists()) d.mkdirs();
                File f = new File(d, NAME);
                FileOutputStream fo = new FileOutputStream(f);
                fo.write(data);
                fo.flush();
                fo.getFD().sync();
                fo.close();
                return f.getAbsolutePath();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 查询 MediaStore 自动改名后的真实文件名，避免界面提示一个不存在的文件名。 */
    static String displayName(ContentResolver cr, Uri uri) {
        Cursor cur = null;
        try {
            cur = cr.query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (Exception ignored) {
        } finally {
            if (cur != null) {
                try { cur.close(); } catch (Exception ignored) { }
            }
        }
        return null;
    }
}
