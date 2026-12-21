package com.huangbh.wxlog;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed / Xposed 入口。
 *
 * 稳定性设计：整个模块只 hook 微信进程里"非混淆"的 WCDB 公开类
 * （旧版 com.tencent.wcdb.database.SQLiteDatabase 的静态 open* 方法，
 * 以及新版 com.tencent.wcdb.core.Database / com.tencent.wcdb.compat.SQLiteDatabase），
 * 且只在方法返回后观察结果（不修改参数、不修改返回值）。
 * 不 hook 任何 com.tencent.mm.* 业务类，不 hook 应用生命周期。
 */
public final class XposedEntry implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !Config.WECHAT_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        if (lpparam.classLoader == null) {
            return;
        }
        // 只在微信主进程工作：子进程没有消息数据库，注册接收器会抢答错误结果
        String processName = lpparam.processName;
        if (processName != null && !processName.isEmpty()
                && !Config.WECHAT_PACKAGE.equals(processName)) {
            safeLog("skip non-main process: " + processName);
            return;
        }
        safeLog("module loading in main process");
        try {
            WcdbHook.install(lpparam.classLoader);
        } catch (Throwable t) {
            safeLog("install failed: " + t);
        }
        // 通过框架类 Application.onCreate 可靠地拿到应用 Context 并注册查询广播接收器，
        // 不依赖 AndroidAppHelper 或 WCDB 打开时机。
        try {
            XposedBridge.hookAllMethods(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        WcdbHook.markAppOnCreate();
                        Object app = param.thisObject;
                        if (app instanceof Context) {
                            // 微信用 Tinker 补丁 dex，应用自己实际的 ClassLoader 是
                            // Context.getClassLoader()（LoadedApk 中被 Tinker 替换过），
                            // 和 handleLoadPackage 拿到的 lpparam.classLoader 不是同一个，
                            // 必须用它再装一次 hook 才能命中运行时的那些类。
                            WcdbHook.install(((Context) app).getClassLoader());
                            ReceiverRegistrar.ensureRegisteredWith((Context) app);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            safeLog("Application.onCreate hook installed");
        } catch (Throwable t) {
            safeLog("hook Application.onCreate failed: " + t);
        }
        // 再兜一层：ActivityThread 无论子类是否调用 super.onCreate，都会走 Instrumentation.callApplicationOnCreate
        try {
            XposedBridge.hookAllMethods(Instrumentation.class, "callApplicationOnCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args != null && param.args.length > 0 && param.args[0] instanceof Context) {
                            WcdbHook.install(((Context) param.args[0]).getClassLoader());
                            ReceiverRegistrar.ensureRegisteredWith((Context) param.args[0]);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            safeLog("Instrumentation.callApplicationOnCreate hook installed");
        } catch (Throwable t) {
            safeLog("hook callApplicationOnCreate failed: " + t);
        }
    }

    static void safeLog(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
            // XposedBridge 不可用时静默，避免影响宿主
        }
    }
}
