package com.huangbh.wxlog;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import de.robv.android.xposed.XposedBridge;

/**
 * 在微信进程里动态注册一个广播接收器，供模块 APP 发起查询请求。
 * 不做轮询、不起后台常驻线程，只在收到广播时触发一次查询。
 */
final class ReceiverRegistrar {
    private ReceiverRegistrar() {}

    private static final Object LOCK = new Object();
    private static boolean registered = false;
    private static int retries = 0;
    private static final int MAX_RETRIES = 20;

    static void ensureRegistered() {
        synchronized (LOCK) {
            if (registered) {
                return;
            }
            Context ctx = null;
            try {
                ctx = AndroidAppHelper.currentApplication();
            } catch (Throwable ignored) {
            }
            if (ctx == null) {
                scheduleRetryLocked();
                return;
            }
            try {
                QueryReceiver receiver = new QueryReceiver();
                IntentFilter filter = new IntentFilter(Config.ACTION_QUERY);
                if (Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    ctx.registerReceiver(receiver, filter);
                }
                registered = true;
                log("query receiver registered");
            } catch (Throwable t) {
                log("registerReceiver failed: " + t);
                scheduleRetryLocked();
            }
        }
    }

    private static void scheduleRetryLocked() {
        if (retries >= MAX_RETRIES) {
            return;
        }
        retries++;
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    ensureRegistered();
                }
            }, 1000L);
        } catch (Throwable ignored) {
        }
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
