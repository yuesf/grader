package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 「进行中的批改」任务状态。
 *
 * 原来这些状态只在 Activity 的内存字段里，App 一退出就没了。
 * 这里把它们落盘到应用私有目录，App 重启后能读回来：
 * 进度页继续显示、上次识别结果可以复用、失败原因也留得住。
 */
public class GradeJob {

    /** 状态文件：filesDir/grade_job.json */
    private final File file;

    public GradeJob(Store db) {
        this.file = new File(db.filesDir(), "grade_job.json");
    }

    /** 内存态，字段与文件一一对应。 */
    public String id = "";
    /** 图片路径（应用私有目录里的压缩副本）。 */
    public String imgPath = "";
    /** 原始 Uri 字符串（可能已失效，仅作展示与重试参考）。 */
    public String uri = "";
    /** 当前阶段文案。 */
    public String stage = "";
    /** 阶段开始时刻，用于算「已 N 秒」。 */
    public long stageStart = 0;
    /** 任务开始时刻。 */
    public long startedAt = 0;
    /** 状态：running / done / failed。 */
    public String state = "";
    /** 失败原因。 */
    public String error = "";
    /** 已识别结果（JSON 数组字符串），重试时复用，不重复上传识别。 */
    public String recogJson = "";
    /** 上次识别的缓存键：uri + 模型名。 */
    public String recogKey = "";
    /** 耗时分段。 */
    public long msTotal = 0, msRecog = 0, msSolve = 0, msJudge = 0;
    public long tokTotal = 0;

    public boolean isRunning() { return "running".equals(state); }
    public boolean exists() { return !id.isEmpty(); }

    public File imgFile() {
        return imgPath == null || imgPath.isEmpty() ? null : new File(imgPath);
    }

    /** 读回上次保存的任务；没有或损坏返回 null。 */
    public static GradeJob load(Store db) {
        GradeJob j = new GradeJob(db);
        try {
            if (!j.file.exists()) return null;
            String text = Store.read(j.file);
            if (text == null || text.trim().isEmpty()) return null;
            JSONObject o = new JSONObject(text);
            j.id = o.optString("id", "");
            if (j.id.isEmpty()) return null;
            j.imgPath = o.optString("imgPath", "");
            j.uri = o.optString("uri", "");
            j.stage = o.optString("stage", "");
            j.stageStart = o.optLong("stageStart", 0);
            j.startedAt = o.optLong("startedAt", 0);
            j.state = o.optString("state", "");
            j.error = o.optString("error", "");
            j.recogJson = o.optString("recogJson", "");
            j.recogKey = o.optString("recogKey", "");
            j.msTotal = o.optLong("msTotal", 0);
            j.msRecog = o.optLong("msRecog", 0);
            j.msSolve = o.optLong("msSolve", 0);
            j.msJudge = o.optLong("msJudge", 0);
            j.tokTotal = o.optLong("tokTotal", 0);
            return j;
        } catch (Exception e) {
            return null;
        }
    }

    /** 落盘。返回是否成功——写失败要让上层知道，不能假装成功。 */
    public boolean save(Store db) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("imgPath", imgPath);
            o.put("uri", uri);
            o.put("stage", stage);
            o.put("stageStart", stageStart);
            o.put("startedAt", startedAt);
            o.put("state", state);
            o.put("error", error);
            o.put("recogJson", recogJson);
            o.put("recogKey", recogKey);
            o.put("msTotal", msTotal);
            o.put("msRecog", msRecog);
            o.put("msSolve", msSolve);
            o.put("msJudge", msJudge);
            o.put("tokTotal", tokTotal);
            writeAtomic(o.toString());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 删掉任务文件（批完或放弃后调用）。 */
    public void clear(Store db) {
        try { if (file.exists()) file.delete(); } catch (Exception ignored) { }
    }

    /** 先写临时文件再改名，避免写一半掉电把状态文件搞坏。 */
    private void writeAtomic(String text) throws Exception {
        File tmp = new File(file.getAbsolutePath() + ".tmp");
        FileOutputStream fos = new FileOutputStream(tmp);
        try {
            fos.write(text.getBytes("utf-8"));
            fos.flush();
            fos.getFD().sync();
        } finally {
            try { fos.close(); } catch (Exception ignored) { }
        }
        if (file.exists()) file.delete();
        if (!tmp.renameTo(file)) {
            // 改名失败就退回直写，至少别把旧状态弄丢
            FileOutputStream fo = new FileOutputStream(file);
            try {
                fo.write(text.getBytes("utf-8"));
                fo.flush();
                fo.getFD().sync();
            } finally {
                try { fo.close(); } catch (Exception ignored) { }
            }
        }
    }

    /** 把已识别结果存进任务，供重试复用。 */
    public void setRecog(JSONArray recog, String key) {
        try {
            recogJson = recog == null ? "" : recog.toString();
            recogKey = key == null ? "" : key;
        } catch (Exception ignored) {
            recogJson = "";
        }
    }

    /** 取回已识别结果；没有或坏了返回 null。 */
    public JSONArray getRecog() {
        if (recogJson == null || recogJson.isEmpty()) return null;
        try {
            return new JSONArray(recogJson);
        } catch (Exception e) {
            return null;
        }
    }
}
