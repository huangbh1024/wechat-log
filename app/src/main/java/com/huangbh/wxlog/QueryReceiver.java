package com.huangbh.wxlog;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XposedBridge;

/**
 * 运行在微信进程内，响应模块 APP 发来的查询广播。
 * 只接受携带正确 token（以及 Android 14+ 的调用包校验）的请求。
 */
final class QueryReceiver extends BroadcastReceiver {

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wxlog-query");
        t.setDaemon(true);
        return t;
    });

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) {
                return;
            }
            String action = intent.getAction();
            boolean isPing = Config.ACTION_PING.equals(action);
            if (!Config.ACTION_QUERY.equals(action) && !isPing) {
                return;
            }
            if (!Config.TOKEN.equals(intent.getStringExtra("token"))) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 34) {
                String from = getSentFromPackage();
                if (from != null
                        && !Config.MODULE_PACKAGE.equals(from)
                        && !"com.android.shell".equals(from)) {
                    return;
                }
            }

            final String requestId = intent.getStringExtra("requestId");
            final String requestJson = intent.getStringExtra("request");
            final PendingResult pending = goAsync();
            final Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;

            final Context contextForPing = context;

            EXECUTOR.execute(() -> {
                String result;
                try {
                    if (isPing) {
                        result = buildPong(contextForPing).toString();
                    } else {
                        JSONObject req = requestJson == null
                                ? new JSONObject() : new JSONObject(requestJson);
                        result = QueryEngine.execute(req).toString();
                    }
                } catch (Throwable t) {
                    result = QueryEngine.failJson("查询失败: "
                            + t.getClass().getSimpleName() + ": " + t.getMessage());
                }
                try {
                    ResultSender.send(appCtx, requestId, result);
                } catch (Throwable t) {
                    log("send result failed: " + t);
                }
                try {
                    pending.finish();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable t) {
            log("onReceive error: " + t);
        }
    }

    private static JSONObject buildPong(Context context) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("type", "pong");
        o.put("sdkInt", Build.VERSION.SDK_INT);
        o.put("hookInstalled", WcdbHook.isInstalled());
        o.put("openHooked", WcdbHook.getOpenHookedCount());
        o.put("insertHooked", WcdbHook.isInsertHooked());
        o.put("dbCount", DbRegistry.size());
        o.put("receiverRegistered", ReceiverRegistrar.isRegistered());
        String version = "";
        String pkg = "";
        try {
            pkg = context.getPackageName();
            Object info = context.getPackageManager().getPackageInfo(pkg, 0);
            if (info != null) {
                Object v = info.getClass().getField("versionName").get(info);
                if (v != null) {
                    version = String.valueOf(v);
                }
            }
        } catch (Throwable ignored) {
        }
        o.put("wechatVersion", version);
        o.put("processPackage", pkg);
        o.put("timestamp", System.currentTimeMillis());
        return o;
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
