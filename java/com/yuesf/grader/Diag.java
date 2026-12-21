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

    public static void dump(Context c, Store db) {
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
        sb.append("历史记录：").append(db.listRecords().size()).append(" 条\n");
        try {
            File nf = new File(c.getFilesDir(), "net.log");
            if (nf.exists() && nf.length() > 0) {
                String all = new String(java.nio.file.Files.readAllBytes(nf.toPath()),
                        java.nio.charset.Charset.forName("UTF-8"));
                String tail = all.length() > 1500 ? all.substring(all.length() - 1500) : all;
                sb.append("--- 网络日志（最近）---\n").append(tail).append("\n");
            }
        } catch (Exception ignored) { }
        sb.append("filesDir：").append(c.getFilesDir().getAbsolutePath()).append("\n");
        sb.append("外部目录：").append(String.valueOf(c.getExternalFilesDir(null))).append("\n");
        write(c, sb.toString());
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

    static void write(Context c, String text) {
        byte[] data = text.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        ContentResolver cr = c.getContentResolver();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                Uri target = null;
                Cursor cur = cr.query(collection, new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{NAME}, null);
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
                if (target == null) return;
                OutputStream os = cr.openOutputStream(target, "wt");
                if (os != null) {
                    os.write(data);
                    os.flush();
                    os.close();
                }
                return;
            }
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) dir.mkdirs();
            FileOutputStream fos = new FileOutputStream(new File(dir, NAME));
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
            fos.close();
        } catch (Exception ignored) {
        }
        // 兜底：应用外部目录再写一份
        try {
            File d = c.getExternalFilesDir(null);
            if (d != null) {
                if (!d.exists()) d.mkdirs();
                FileOutputStream fo = new FileOutputStream(new File(d, NAME));
                fo.write(data);
                fo.flush();
                fo.getFD().sync();
                fo.close();
            }
        } catch (Exception ignored) {
        }
    }
}
