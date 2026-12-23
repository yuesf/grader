package com.yuesf.grader;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.accounts.AccountManagerCallback;
import android.accounts.AccountManagerFuture;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 通过标准 Android AccountManager 申请设备账号 token，并实测能否作 8765 MCP 的 Bearer。
 *
 * 已实测（2026-12-23 12:48，见 docs/端侧多模态接入-分析与开发交接.md §14.5.11）：
 *   - 第三方 App 可以自助弹出系统授权页（GrantPermissionActivity），拿到 232 位 basic authtoken；
 *   - 但 8765 initialize 仍 401：ability.apk 的 RemoteKeyValidator (Ln4/H.verify)
 *     把 {api_key, package_name, md5} POST 到云端 verify，只有云端回 {"ok":true} 才放行；
 *     账号 OAuth token 不是云端登记的那把 api_key。
 *
 * 保留此入口作为诊断工具（验证账号登录态与授权链），不把它当作 8765 的密钥来源。
 * 铁律：只如实返回申请与探测结果，拿不到就报错，不编数据。
 */
public class AccountAuth {

    public static final String ACCOUNT_TYPE = "com.stepos.account";
    public static final String ACCOUNT_NAME = "unknown";
    public static final String AUTH_TOKEN_TYPE = "basic";
    public static final String KEY_AUTHTOKEN = "authtoken";

    public interface Callback {
        /** token 为 null 表示失败，detail 始终是真实原因。 */
        void onDone(String token, String detail);
    }

    /** 异步发起系统账号授权弹窗；结果回调到主线程。 */
    public static void request(Activity act, final Callback cb) {
        final AccountManager am = AccountManager.get(act);
        Account[] accounts = am.getAccountsByType(ACCOUNT_TYPE);
        Account acct = accounts.length > 0 ? accounts[0] : new Account(ACCOUNT_NAME, ACCOUNT_TYPE);

        // 与 ability.apk 内嵌 Authenticator.getAuthToken 的 options 保持一致
        Bundle options = new Bundle();
        options.putBoolean("invalidateToken", false);
        options.putBoolean("retry", true);

        final Handler main = new Handler(Looper.getMainLooper());
        am.getAuthToken(acct, AUTH_TOKEN_TYPE, options, act, new AccountManagerCallback<Bundle>() {
            @Override
            public void run(final AccountManagerFuture<Bundle> future) {
                // getResult 可能阻塞，放后台线程；回调主线程给 UI
                new Thread(() -> {
                    String token = null;
                    String detail;
                    try {
                        Bundle res = future.getResult(30, TimeUnit.SECONDS);
                        if (res == null) {
                            detail = "账号授权返回空 Bundle";
                        } else if (res.containsKey(KEY_AUTHTOKEN)) {
                            token = res.getString(KEY_AUTHTOKEN);
                            detail = token == null || token.trim().isEmpty()
                                    ? "返回了 authtoken 但内容为空" : "已拿到账号 token（" + token.length() + " 位）";
                        } else if (res.containsKey("intent")) {
                            Intent i = res.getParcelable("intent");
                            detail = "系统要求进一步登录/确认：" + (i == null ? "（无 intent 详情）" : i.toString());
                        } else {
                            detail = "未返回 authtoken，Bundle keys=" + res.keySet()
                                    + "，errorMessage=" + res.getString("errorMessage");
                        }
                    } catch (Throwable t) {
                        detail = "账号授权失败：" + DeviceModel.msg(t);
                    }
                    final String ft = token;
                    final String fd = detail;
                    main.post(() -> cb.onDone(ft, fd));
                }).start();
            }
        }, main);
    }

    /**
     * 用账号 token 验证 8765 MCP：initialize → notifications/initialized → tools/list。
     * 返回多行诊断文本，不含 token 明文。
     */
    public static String verify8765(String token) {
        StringBuilder sb = new StringBuilder();
        if (token == null || token.trim().isEmpty()) {
            return "没有可用的账号 token，跳过 8765 验证。";
        }
        Map<String, String> h = DeviceModel.bearer(token.trim());
        try {
            DeviceModel.Resp init = DeviceModel.post(DeviceModel.open(""), DeviceModel.initBody(), h);
            sb.append("initialize -> HTTP ").append(init.status)
                    .append(" ").append(DeviceModel.cut(init.body, 220));
            if (init.status != 200) return sb.toString();

            String sid = init.sessionId;
            if (sid != null && !sid.isEmpty()) h.put("Mcp-Session-Id", sid);
            try {
                DeviceModel.post(DeviceModel.open(""),
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", h);
            } catch (Exception ignored) { }

            JSONObject list = new JSONObject();
            list.put("jsonrpc", "2.0");
            list.put("id", 2);
            list.put("method", "tools/list");
            list.put("params", new JSONObject());
            DeviceModel.Resp tools = DeviceModel.post(DeviceModel.open(""), list.toString(), h);
            sb.append("\ntools/list -> HTTP ").append(tools.status);
            JSONObject obj = DeviceModel.parseJsonLoose(tools.body);
            if (obj != null) {
                JSONObject res = obj.optJSONObject("result");
                JSONArray arr = res == null ? null : res.optJSONArray("tools");
                if (arr != null) {
                    sb.append("（共 ").append(arr.length()).append(" 个工具）");
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject t = arr.optJSONObject(i);
                        if (t == null) continue;
                        String name = t.optString("name");
                        if ("image".equals(name) || i < 8) {
                            sb.append("\n  · ").append(name)
                                    .append(" — ").append(t.optString("description", ""))
                                    .append(" schema=").append(t.optJSONObject("inputSchema"));
                        }
                    }
                } else {
                    sb.append(" ").append(DeviceModel.cut(tools.body, 300));
                }
            } else {
                sb.append(" ").append(DeviceModel.cut(tools.body, 300));
            }
        } catch (Throwable t) {
            sb.append("\n8765 请求抛错：").append(DeviceModel.msg(t));
        }
        return sb.toString();
    }
}
