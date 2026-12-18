package com.huangbh.wxlog;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed / Xposed 入口。
 *
 * 稳定性设计：整个模块只 hook 微信进程里一个"非混淆"的框架层类
 * com.tencent.wcdb.database.SQLiteDatabase 的静态 open* 方法，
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
        try {
            WcdbHook.install(lpparam.classLoader);
        } catch (Throwable t) {
            safeLog("install failed: " + t);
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
