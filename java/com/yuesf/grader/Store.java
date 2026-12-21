package com.yuesf.grader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 配置 + 记录持久化。
 * 配置以 filesDir/config.json 为主存储（写入时 fsync + 原子替换），SharedPreferences 只作镜像，
 * 另留 config_backup.json 第二份存档。记录以文件形式存在 filesDir/records 下。
 */
public class Store {

    static final String[] CFG_KEYS = {"apiBase", "apiKey", "modelVision", "modelText"};

    private final SharedPreferences sp;
    private final File recordsDir;
    public final File pagesDir;
    private final File cfgFile;
    private final File cfgBackup;

    /** 内存态配置，读写都走这里，落盘靠 saveAll()。 */
    private final JSONObject cfg = new JSONObject();

    public Store(Context c) {
        sp = c.getSharedPreferences("grader", Context.MODE_PRIVATE);
        recordsDir = new File(c.getFilesDir(), "records");
        if (!recordsDir.exists()) recordsDir.mkdirs();
        pagesDir = new File(c.getFilesDir(), "pages");
        if (!pagesDir.exists()) pagesDir.mkdirs();
        cfgFile = new File(c.getFilesDir(), "config.json");
        cfgBackup = new File(c.getFilesDir(), "config_backup.json");
        load();
    }

    /* ---------- 加载 ---------- */

    void load() {
        loadFile(cfgFile);
        loadFile(cfgBackup);
        // 任何一项还是空的，就从旧的 SharedPreferences 里补（首次升级 / 文件被清时）
        for (String k : CFG_KEYS) {
            if (cfg.optString(k, "").isEmpty()) {
                String v = sp.getString(k, "");
                if (v != null && !v.isEmpty()) {
                    try { cfg.put(k, v); } catch (Exception ignored) { }
                }
            }
        }
        // 启动计数：能跨重启累加说明写入是有效的；每次都从 1 开始说明数据目录被清了
        try {
            cfg.put("launchCount", cfg.optInt("launchCount", 0) + 1);
            cfg.put("lastOpen", System.currentTimeMillis());
        } catch (Exception ignored) { }
        saveAll();
    }

    boolean loadFile(File f) {
        try {
            if (!f.exists() || f.length() == 0) return false;
            JSONObject o = new JSONObject(read(f));
            for (String k : CFG_KEYS) {
                String v = o.optString(k, "");
                if (!v.isEmpty()) cfg.put(k, v);
            }
            int lc = o.optInt("launchCount", 0);
            if (lc > 0) cfg.put("launchCount", lc);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /* ---------- 保存 ---------- */

    public boolean saveAll() {
        boolean ok = writeFile(cfgFile);
        writeFile(cfgBackup);
        SharedPreferences.Editor e = sp.edit();
        for (String k : CFG_KEYS) e.putString(k, cfg.optString(k, ""));
        boolean ok2 = e.commit();
        return ok && ok2;
    }

    boolean writeFile(File f) {
        FileOutputStream fos = null;
        try {
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            fos = new FileOutputStream(tmp);
            fos.write(cfg.toString().getBytes("utf-8"));
            fos.flush();
            fos.getFD().sync();
            fos.close();
            fos = null;
            if (f.exists()) f.delete();
            if (tmp.renameTo(f)) return true;
            return f.exists() && f.length() > 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) { }
        }
    }

    /* ---------- 配置读写 ---------- */

    public String get(String k, String def) {
        String v = cfg.optString(k, "");
        return v == null || v.isEmpty() ? def : v;
    }

    public boolean put(String k, String v) {
        try { cfg.put(k, v == null ? "" : v); } catch (Exception ignored) { return false; }
        return saveAll();
    }

    public String apiBase() { return get("apiBase", ""); }
    public String apiKey() { return get("apiKey", ""); }
    public String modelVision() { return get("modelVision", "MiniMax-M4"); }
    public String modelText() { return get("modelText", "MiniMax-M4"); }

    public boolean hasApi() {
        return !apiBase().isEmpty() && !apiKey().isEmpty();
    }

    /** 拉取到的模型候选列表，跟着配置一起落盘，重启后下拉不为空。 */
    public java.util.List<String> modelList() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        try {
            JSONArray a = new JSONArray(cfg.optString("modelList", "[]"));
            for (int i = 0; i < a.length(); i++) {
                String v = a.optString(i, "");
                if (!v.isEmpty()) out.add(v);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public boolean putModelList(java.util.List<String> ids) {
        try {
            cfg.put("modelList", new JSONArray(ids));
        } catch (Exception ignored) {
            return false;
        }
        return saveAll();
    }

    /* ---------- 诊断信息 ---------- */

    public int launchCount() { return cfg.optInt("launchCount", 0); }

    public String diag() {
        String t = "--";
        try {
            if (cfgFile.exists())
                t = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                        .format(new java.util.Date(cfgFile.lastModified()));
        } catch (Exception ignored) { }
        return "启动第 " + launchCount() + " 次"
                + "\n配置文件：" + (cfgFile.exists() ? cfgFile.length() + " 字节" : "不存在")
                + "，写入于 " + t
                + "\n备份文件：" + (cfgBackup.exists() ? cfgBackup.length() + " 字节" : "不存在")
                + "\n历史记录：" + listRecords().size() + " 条"
                + "\n原图：" + countPages() + " 张";
    }

    int countPages() {
        String[] fs = pagesDir.list();
        return fs == null ? 0 : fs.length;
    }

    /** 写一个标记再读回来，验证这台机器上写盘是否真的生效。 */
    public String writeTest() {
        long now = System.currentTimeMillis();
        try { cfg.put("probe", String.valueOf(now)); } catch (Exception ignored) { }
        boolean ok = saveAll();
        String back = cfg.optString("probe", "");
        return "写入 " + (ok ? "成功" : "失败")
                + "\n回读：" + (String.valueOf(now).equals(back) ? "一致" : "不一致（" + back + "）")
                + "\n文件：" + (cfgFile.exists() ? cfgFile.length() + " 字节" : "不存在");
    }

    /* ---------- 记录 ---------- */

    public File recordDir() { return recordsDir; }

    public File recordFile(String id) { return new File(recordsDir, id + ".json"); }

    public boolean saveRecord(JSONObject rec) {
        try {
            File f = recordFile(rec.getString("id"));
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(rec.toString().getBytes("utf-8"));
            fos.flush();
            fos.getFD().sync();
            fos.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public List<JSONObject> listRecords() {
        List<JSONObject> out = new ArrayList<>();
        File[] fs = recordsDir.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            if (!f.getName().endsWith(".json")) continue;
            try {
                out.add(new JSONObject(read(f)));
            } catch (Exception ignored) {
            }
        }
        Collections.sort(out, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                return Long.compare(b.optLong("ts"), a.optLong("ts"));
            }
        });
        return out;
    }

    public void deleteRecord(JSONObject rec) {
        try {
            JSONArray imgs = rec.optJSONArray("imgs");
            if (imgs != null) {
                for (int i = 0; i < imgs.length(); i++) {
                    File f = new File(imgs.optString(i));
                    if (f.exists()) f.delete();
                }
            }
            File rf = recordFile(rec.getString("id"));
            if (rf.exists()) rf.delete();
        } catch (Exception ignored) {
        }
    }

    static String read(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "utf-8");
    }
}
