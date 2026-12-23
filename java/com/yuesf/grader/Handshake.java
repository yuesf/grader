package com.yuesf.grader;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.io.FileDescriptor;

/**
 * 端侧 MCP 握手探针：走阶跃的 ContentProvider 入口，拿本地运行凭证。
 *
 * 【协议来源】阶跃 ability.apk 反编译（com.stepos.ability 1.5.1）：
 *   provider com.stepos.ability.mcpserver.handshake.McpHandshakeProvider
 *     authority = com.stepos.ability.mcp
 *     exported  = true，且没有 permission / readPermission / writePermission
 *     UriMatcher 只注册一条路由： path = "handshake"  -> code 1
 *
 *   query(uri, ...) 行为：
 *     - 只认 content://com.stepos.ability.mcp/handshake
 *     - 取 Binder.getCallingUid()，按 UID >= 10000 判定「是不是 App 进程」
 *       （shell 的 UID 是 2000，会被拒，所以只能由 App 自己调）
 *     - 过握手限流闸（perUid / burst / perMinute）
 *     - 等 MCP 服务进入 Running，返回 "Handshake granted: uid=..."
 *
 *   call(method, arg, extras) 行为：
 *     - 只认 method = "registerRuntimeV1"
 *     - extras 里要带 "runtime_token"（IBinder）与 "caller_package"（String）
 *     - 用 callingUid + caller_package 解析身份，注册 RuntimeToken
 *
 * 也就是说：端侧凭证不是预置密钥，而是**握手后由设备签发的一枚运行票据**。
 *
 * 铁律：探针只探测、不编数据。任何一步失败就如实返回原因。
 */
public class Handshake implements DeviceModel.CredentialProvider {

    /**
     * 把自己注册成端侧通道的凭证提供者（App 启动时调一次）。
     * 注册后 DeviceModel 就能拿到握手换来的运行凭证。
     */
    public static void install() {
        DeviceModel.credentialProvider = new Handshake();
    }

    @Override
    public String runtimeId() { return runtimeId; }

    @Override
    public String detail() { return lastDetail; }

    private static final String TAG = "grader";
    /** 握手 provider 的完整 URI（UriMatcher 只注册了 /handshake 这一条）。 */
    public static final String URI_HANDSHAKE = "content://com.stepos.ability.mcp/handshake";
    /** 注册运行凭证时用的 method 名。 */
    public static final String METHOD_REGISTER = "registerRuntimeV1";
    /** extras 里的键名。 */
    public static final String EXTRA_TOKEN = "runtime_token";
    public static final String EXTRA_CALLER = "caller_package";

    /** 探测结果，界面上如实显示。 */
    public static String lastDetail = "";

    /**
     * 完整探测：先 query 拿端口与放行结论，再 call 拿运行凭证。
     * 返回 true 表示拿到了可用凭证。
     */
    public static boolean probe(Context ctx) {
        lastDetail = "";
        try {
            // ---- 第一步：query 握手，看设备放不放行，并拿到 nonce ----
            String q = query(ctx);
            if (q == null || q.isEmpty()) {
                if (lastDetail.isEmpty()) lastDetail = "query 没有返回内容";
                return false;
            }
            nonce = pick(q, "nonce");
            String qDetail = "query -> " + q;

            // ---- 第二步：call 注册运行凭证 ----
            Bundle b = call(ctx);
            if (b == null) {
                lastDetail = qDetail + "；" + lastDetail;
                return false;
            }
            // 判定依据：拿到 runtime_id（call() 返回的是 runtime_id + extension_version）
            boolean ok = runtimeId != null && !runtimeId.isEmpty();
            lastDetail = qDetail + "；" + lastDetail;
            return ok;
        } catch (Throwable t) {
            lastDetail = "握手失败：" + msg(t);
            return false;
        }
    }

    /**
     * 用自选 api_key 建立本地身份绑定。
     *
     * 反编译自 McpHandshakeProvider.query()：
     *   selection == "api_key" 时，从 selectionArgs 取第一个非空字符串作为 key，
     *   调 identityResolver().b(uid, package) 得到 AppIdentity，
     *   再调 identityRegistry().a(key, identity, uid) 把 key 绑定到本地身份。
     * 之后 8765 的 BoundIdentityKeyValidator 用 registry.d(key) 命中绑定，
     * 直接放行，不查云端 —— 这就是「本地模型不需要账号级 key」的实现。
     */
    public static String bindApiKey(Context ctx, String key) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            Cursor c = cr.query(Uri.parse(URI_HANDSHAKE), null, "api_key", new String[]{key}, null);
            if (c == null) return "";
            try {
                if (!c.moveToFirst()) return "";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < c.getColumnCount(); i++) {
                    String v = c.getString(i);
                    if (v == null) continue;
                    if (sb.length() > 0) sb.append(" | ");
                    sb.append(c.getColumnName(i)).append("=").append(v);
                }
                return sb.toString();
            } finally {
                c.close();
            }
        } catch (Throwable t) {
            lastDetail = "bindApiKey 抛错：" + msg(t);
            return "";
        }
    }

    /** 调 query：content://com.stepos.ability.mcp/handshake。返回第一行文本。 */
    public static String query(Context ctx) {
        return query(ctx, null, null);
    }

    public static String query(Context ctx, String selection, String[] args) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            Cursor c = cr.query(Uri.parse(URI_HANDSHAKE), null, selection, args, null);
            if (c == null) return "";
            try {
                if (!c.moveToFirst()) return "";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < c.getColumnCount(); i++) {
                    String name = c.getColumnName(i);
                    String v = c.getString(i);
                    if (v == null) continue;
                    if (sb.length() > 0) sb.append(" | ");
                    sb.append(name).append("=").append(v);
                }
                return sb.toString();
            } finally {
                c.close();
            }
        } catch (Throwable t) {
            lastDetail = "query 抛错：" + msg(t);
            return "";
        }
    }

    /** call() 返回的键：runtime_id 是 UUID 形态的运行凭证 id，extension_version 是协议版本。 */
    public static final String EXTRA_RUNTIME_ID = "runtime_id";
    public static final String EXTRA_EXTENSION_VERSION = "extension_version";

    /** 握手拿到的运行凭证（runtime_id），可能为空。 */
    public static String runtimeId = "";
    /** 握手拿到的协议版本。 */
    public static int extensionVersion = -1;
    /** 握手拿到的挑战码（nonce），后续 HTTP 请求要带。 */
    public static String nonce = "";

    /**
     * 调 call("registerRuntimeV1") 注册运行凭证。
     * runtime_token 这枚 Binder 由 App 提供（一般是 App 自己的 Binder 对象），
     * 阶跃用它建立「进程死亡即失效」的双向绑定。
     *
     * 契约（反编译自 ability 1.5.1 的 McpHandshakeProvider.call）：
     *   method  = "registerRuntimeV1"
     *   extras  = runtime_token(IBinder, 必填) + caller_package(String, 必填)
     *   returns = runtime_id(String, UUID) + extension_version(int)
     */
    public static Bundle call(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            Bundle extras = new Bundle();
            extras.putBinder(EXTRA_TOKEN, new ProbeToken());
            extras.putString(EXTRA_CALLER, ctx.getPackageName());
            // arg 也传包名：不同版本阶跃可能从 arg 或 extras 取，两边都给
            Bundle r = cr.call(Uri.parse(URI_HANDSHAKE), METHOD_REGISTER, ctx.getPackageName(), extras);
            runtimeId = "";
            extensionVersion = -1;
            if (r == null) {
                lastDetail = "call 返回 null（身份解析失败或运行时注册被拒）";
            } else {
                runtimeId = r.getString(EXTRA_RUNTIME_ID, "");
                extensionVersion = r.getInt(EXTRA_EXTENSION_VERSION, -1);
                StringBuilder sb = new StringBuilder("call 返回：");
                for (String k : r.keySet()) {
                    Object v = r.get(k);
                    sb.append(k).append("=").append(v).append(" ");
                }
                lastDetail = sb.toString();
            }
            return r;
        } catch (Throwable t) {
            lastDetail = "call 抛错：" + msg(t);
            return null;
        }
    }

    /** 给阶跃做死亡绑定的占位 Binder：它只需要一个能 linkToDeath 的对象。 */
    public static class ProbeToken extends android.os.Binder {
    }

    /** 从 "k=v | k2=v2" 里取某个键的值。 */
    static String pick(String text, String key) {
        if (text == null) return "";
        for (String part : text.split("\\|")) {
            String t = part.trim();
            if (t.startsWith(key + "=")) return t.substring(key.length() + 1).trim();
        }
        return "";
    }

    static String msg(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }
}
