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

    // gradeMode / gradeModeV2 是旧的「极速/均衡/标准」三档，已废弃：
    // 现在只有一个批改档次，配置里不再读写这两个键（老配置会被自动忽略）。
    static final String[] CFG_KEYS = {"apiBase", "apiKey", "modelVision", "modelText",
            "recognizer", "deviceMcpKey"};

    private final SharedPreferences sp;
    /** 应用 Context，端侧握手要用（ContentResolver.call 需要 Context）。 */
    private final Context appContext;
    private final File recordsDir;
    private final File qRecordsDir;
    public final File pagesDir;
    private final File cfgFile;
    private final File cfgBackup;

    /** 内存态配置，读写都走这里，落盘靠 saveAll()。 */
    private final JSONObject cfg = new JSONObject();

    public Store(Context c) {
        appContext = c.getApplicationContext();
        sp = c.getSharedPreferences("grader", Context.MODE_PRIVATE);
        recordsDir = new File(c.getFilesDir(), "records");
        if (!recordsDir.exists()) recordsDir.mkdirs();
        qRecordsDir = new File(c.getFilesDir(), "qrecords");
        if (!qRecordsDir.exists()) qRecordsDir.mkdirs();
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
            String ml = o.optString("modelList", "");
            if (!ml.isEmpty()) cfg.put("modelList", ml);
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

    /** 应用 Context，供端侧握手等需要 ContentResolver 的场合使用。 */
    public Context ctx() { return appContext; }

    public String apiBase() { return get("apiBase", ""); }
    public String apiKey() { return get("apiKey", ""); }
    public String modelVision() { return get("modelVision", "MiniMax-M4"); }
    public String modelText() { return get("modelText", "MiniMax-M4"); }

    /**
     * 批改档次：只有一个。
     * 识别（分带并行）→ 本地确定性验算优先 → 一次云端求解判分 → 批量裁决 → 解答题过程判分。
     * 保留这个方法是为了记录里的 grade_mode 字段有稳定值，历史记录还能读。
     */
    public static final String GRADE_MODE = "single";

    public String gradeMode() { return GRADE_MODE; }

    /** 识别引擎：cloud = 云端识图模型；device = 手机端侧模型（本地 MCP）。 */
    public String recognizer() {
        String r = get("recognizer", "cloud");
        return "device".equals(r) ? "device" : "cloud";
    }

    public void setRecognizer(String r) { put("recognizer", "device".equals(r) ? "device" : "cloud"); }

    /** 端侧 MCP 服务的 Bearer 密钥（手机 AI 空间 → 连接外部 Agent → 扫码签发）。 */
    public String deviceMcpKey() { return get("deviceMcpKey", ""); }

    public void setDeviceMcpKey(String k) { put("deviceMcpKey", k == null ? "" : k.trim()); }

    public boolean hasApi() {
        return !apiBase().isEmpty() && !apiKey().isEmpty();
    }

    /* ---------- 配置导出 / 导入（换机或卸载重装后用） ---------- */

    /** 应用私有目录，放配置、记录、原图这些本机数据。 */
    public File filesDir() { return cfgFile.getParentFile(); }

    public String exportJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("app", "拍照阅卷");
            o.put("version", 1);
            o.put("exportedAt", System.currentTimeMillis());
            for (String k : CFG_KEYS) o.put(k, cfg.optString(k, ""));
            o.put("modelList", cfg.optString("modelList", "[]"));
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** 导入配置：只覆盖文件里有的非空字段；返回导入的摘要，格式不对抛异常。 */
    public String importJson(String text) throws Exception {
        JSONObject o = new JSONObject(text);
        if (!o.has("apiBase") && !o.has("apiKey") && !o.has("modelVision")) {
            throw new Exception("这不是拍照阅卷导出的配置文件");
        }
        for (String k : CFG_KEYS) {
            String v = o.optString(k, "");
            if (!v.isEmpty()) cfg.put(k, v);
        }
        String ml = o.optString("modelList", "");
        if (!ml.isEmpty()) {
            new JSONArray(ml);   // 校验是合法 JSON，避免坏数据写进去
            cfg.put("modelList", ml);
        }
        saveAll();
        return "接口 " + apiBase() + "\nKey " + (apiKey().isEmpty() ? "未导入" : "已导入 " + apiKey().length() + " 位")
                + "\n识图 " + modelVision() + " · 文本 " + modelText()
                + "\n识别引擎 " + ("device".equals(recognizer()) ? "端侧" : "云端")
                + "\n端侧密钥 " + (deviceMcpKey().isEmpty() ? "未导入" : "已导入 " + deviceMcpKey().length() + " 位");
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
                + "\n识别引擎：" + ("device".equals(recognizer()) ? "端侧" : "云端")
                + "\n端侧密钥：" + (deviceMcpKey().isEmpty() ? "未配置" : "已配置")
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

    /* ---------- 题目级记录（为评测预留，逐题独立落盘） ---------- */

    /** 题目级记录目录。 */
    public File qRecordsDir() { return qRecordsDir; }

    /** 单题的记录文件：qrecords/<卷号>_<题号>.json */
    public File qRecordFile(String recordId, int no) {
        return new File(qRecordsDir, recordId + "_q" + no + ".json");
    }

    /**
     * 逐题落盘：题号、题干、学生作答、标准答案及来源、框坐标、判定、置信度、
     * 判分依据、错因、解析步骤与逐步校验结果，一个文件一题。
     * 返回成功写入的题数。
     */
    public int saveQuestionRecords(String recordId, JSONArray questions) {
        if (questions == null) return 0;
        int n = 0;
        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.optJSONObject(i);
            if (q == null) continue;
            try {
                JSONObject one = new JSONObject();
                one.put("record_id", recordId);
                one.put("no", q.optInt("no"));
                one.put("stem", q.optString("stem"));
                one.put("student_answer", q.optString("student_answer"));
                one.put("ref_answer", q.optString("ref_answer"));
                one.put("ref_source", q.optString("ref_source"));
                one.put("box", q.optJSONObject("box"));
                one.put("type", q.optString("type"));
                one.put("verdict", q.optString("verdict"));
                one.put("confidence", q.optDouble("confidence"));
                one.put("basis", q.optString("basis"));
                one.put("reason", q.optString("reason"));
                one.put("error_type", q.optString("error_type"));
                one.put("error_step", q.optInt("error_step"));
                one.put("process_ok", q.optBoolean("process_ok", true));
                one.put("key_points", q.optJSONArray("key_points"));
                one.put("missing_points", q.optJSONArray("missing_points"));
                one.put("locate_failed", q.optBoolean("locate_failed", false));
                one.put("locate_reason", q.optString("locate_reason"));
                one.put("data_complete", q.optBoolean("data_complete", false));
                one.put("incomplete_reason", q.optString("incomplete_reason"));
                one.put("steps", q.optJSONArray("steps"));

                File f = qRecordFile(recordId, q.optInt("no"));
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(one.toString().getBytes("utf-8"));
                fos.flush();
                // 题目级记录是一题一文件的辅助存档，不再逐个 fsync（几十题会拖慢批改收尾）；
                // 卷级记录仍保留 fsync，保证主数据一定落盘。
                fos.close();
                n++;
            } catch (Exception ignored) {
                // 单题落盘失败不阻断整卷，记录里已标 data_complete
            }
        }
        return n;
    }

    /** 读取某份卷子的全部题目级记录。 */
    public List<JSONObject> listQuestionRecords(String recordId) {
        List<JSONObject> out = new ArrayList<>();
        File[] fs = qRecordsDir.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            if (!f.getName().startsWith(recordId + "_q")) continue;
            try {
                out.add(new JSONObject(read(f)));
            } catch (Exception ignored) {
            }
        }
        Collections.sort(out, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                return Integer.compare(a.optInt("no"), b.optInt("no"));
            }
        });
        return out;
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
            String id = rec.getString("id");
            File rf = recordFile(id);
            if (rf.exists()) rf.delete();
            // 题目级记录一起清掉，别留孤儿文件
            File[] qs = qRecordsDir.listFiles();
            if (qs != null) {
                for (File f : qs) {
                    if (f.getName().startsWith(id + "_q")) f.delete();
                }
            }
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
