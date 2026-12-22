package com.yuesf.grader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;

/**
 * 整卷批改结果缓存。
 *
 * 背景：MiniMax 识图模型 temperature 固定为 1（传 0 会被拒），同一张卷子
 * 每次识别的题干、算出的标准答案都会漂移，导致「三次批改三个结果」。
 * 对同一张图片，本地验算能覆盖的题是确定的；覆盖不了的题靠缓存首次结果，
 * 保证用户反复批改同一张图时看到的东西完全一致。
 *
 * 缓存键 = 图片内容 MD5 + 识图模型 + 文本模型 + 提示词版本。
 * 换模型或改提示词后键自动变化，不会拿旧结果冒充新结果。
 */
public class ResultCache {

    private final File dir;

    public ResultCache(Store db) {
        dir = new File(db.filesDir(), "resultcache");
        if (!dir.exists()) dir.mkdirs();
    }

    /** 算缓存键；任何一步失败返回 null（那就跳过缓存，正常走模型）。 */
    public String key(File img, String visionModel, String textModel, String promptVersion, String mode) {
        if (img == null || !img.exists()) return null;
        try {
            byte[] data = Model.readAll(img);
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
            // 批改模式也要进键：极速模式的判定是识图模型给的，标准模式是文本模型给的，
            // 两种结果不能互相复用，否则换了模式还是拿到上一种的结果。
            sb.append('|').append(visionModel).append('|').append(textModel)
                    .append('|').append(promptVersion).append('|').append(mode == null ? "" : mode);
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private File file(String key) {
        // 键里含 | 和模型名，不能直接当文件名；再哈希一次成正十六进制
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(key.getBytes("utf-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return new File(dir, sb.toString() + ".json");
        } catch (Exception e) {
            return new File(dir, "cache.json");
        }
    }

    /** 读缓存；没有或损坏返回 null。 */
    public JSONArray load(String key) {
        if (key == null) return null;
        try {
            File f = file(key);
            if (!f.exists()) return null;
            String text = Store.read(f);
            if (text == null || text.trim().isEmpty()) return null;
            JSONObject o = new JSONObject(text);
            return o.optJSONArray("questions");
        } catch (Exception e) {
            return null;
        }
    }

    /** 写缓存：只存判定结果（题干/答案/verdict），耗时与 token 不存，展示时仍标「复用缓存」。 */
    public boolean save(String key, JSONArray questions, int right, int wrong, int unsure) {
        if (key == null || questions == null) return false;
        try {
            JSONObject o = new JSONObject();
            o.put("questions", questions);
            o.put("right", right);
            o.put("wrong", wrong);
            o.put("unsure", unsure);
            o.put("ts", System.currentTimeMillis());
            File tmp = new File(file(key).getAbsolutePath() + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(o.toString().getBytes("utf-8"));
                fos.flush();
                fos.getFD().sync();
            } finally {
                fos.close();
            }
            File target = file(key);
            if (target.exists()) target.delete();
            return tmp.renameTo(target);
        } catch (Exception e) {
            return false;
        }
    }
}
