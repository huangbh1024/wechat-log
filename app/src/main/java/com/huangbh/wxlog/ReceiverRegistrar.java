package com.huangbh.wxlog;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import de.robv.android.xposed.XposedBridge;

/**
 * 在微信进程里动态注册一个广播接收器，供模块 APP 发起查询/诊断请求。
 * 优先通过 Application.onCreate hook 传入的 Context 注册，
 * AndroidAppHelper 仅作为兜底；不做轮询、不起后台常驻线程。
 */
final class ReceiverRegistrar {
    private ReceiverRegistrar() {}

    private static final Object LOCK = new Object();
    private static boolean registered = false;
    private static int retries = 0;
    private static final int MAX_RETRIES = 20;
    private static volatile Context appContext = null;

    static void ensureRegisteredWith(Context context) {
        if (context == null) {
            return;
        }
        if (appContext == null) {
            try {
                appContext = context.getApplicationContext() != null
                        ? context.getApplicationContext() : context;
            } catch (Throwable t) {
                appContext = context;
            }
        }
        synchronized (LOCK) {
            if (registered) {
                return;
            }
            registerLocked(appContext);
        }
    }

    static void ensureRegistered() {
        synchronized (LOCK) {
            if (registered) {
                return;
            }
            Context ctx = appContext;
            if (ctx == null) {
                try {
                    ctx = AndroidAppHelper.currentApplication();
                } catch (Throwable ignored) {
                }
            }
            if (ctx == null) {
                scheduleRetryLocked();
                return;
            }
            appContext = ctx;
            registerLocked(ctx);
        }
    }

    private static void registerLocked(Context ctx) {
        try {
            QueryReceiver receiver = new QueryReceiver();
            IntentFilter filter = new IntentFilter();
            filter.addAction(Config.ACTION_QUERY);
            filter.addAction(Config.ACTION_PING);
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

    static boolean isRegistered() {
        return registered;
    }

    static Context getAppContext() {
        Context ctx = appContext;
        if (ctx != null) {
            return ctx;
        }
        try {
            ctx = AndroidAppHelper.currentApplication();
        } catch (Throwable ignored) {
        }
        if (ctx != null) {
            appContext = ctx;
        }
        return ctx;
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
