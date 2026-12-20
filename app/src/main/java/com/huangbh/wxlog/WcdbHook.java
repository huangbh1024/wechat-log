package com.huangbh.wxlog;

import java.lang.reflect.Method;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 只 hook WCDB 的 open* 静态方法，在返回后拿到已解密、已打开的 SQLiteDatabase 实例。
 *
 * 为什么选这里：
 * 1. com.tencent.wcdb.database.SQLiteDatabase 是腾讯开源的 WCDB 类名，不被微信混淆；
 * 2. open* 的返回对象自带密钥，无需抓密钥、无需离线解密；
 * 3. after hook 不改变任何入参/返回值，异常全部吞掉，对微信行为零侵入。
 */
final class WcdbHook {
    private WcdbHook() {}

    private static final String WCDB_DB_CLASS = "com.tencent.wcdb.database.SQLiteDatabase";
    private static final String[] OPEN_METHODS = {
            "openDatabase", "openOrCreateDatabase", "open"
    };

    private static final Object LOCK = new Object();
    private static volatile boolean installed = false;
    private static volatile int openHookedCount = 0;
    private static volatile int stdOpenHookedCount = 0;
    private static volatile boolean insertHooked = false;
    private static volatile boolean wcdbClassFound = false;
    private static volatile String lastError = "";
    private static volatile ClassLoader wechatLoader = null;

    static void install(ClassLoader loader) {
        synchronized (LOCK) {
            if (installed) {
                return;
            }
            wechatLoader = loader;
            Class<?> dbClass = null;
            try {
                dbClass = XposedHelpers.findClass(WCDB_DB_CLASS, loader);
                wcdbClassFound = true;
            } catch (Throwable t) {
                lastError = "WCDB class not found: " + t;
                XposedEntry.safeLog(lastError);
            }
            if (dbClass == null) {
                // WCDB 类找不到时也尝试标准 SQLite（兼容未来数据库层变化），不直接返回
                installStdSqlite(loader);
                return;
            }

            final XC_MethodHook callback = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object db = param.getResult();
                        if (db == null) {
                            return;
                        }
                        String path = pathOf(db);
                        if (path == null || path.isEmpty()) {
                            return;
                        }
                        DbRegistry.offer(db, path);
                    } catch (Throwable t) {
                        // 绝不向宿主抛异常
                        XposedEntry.safeLog("afterHookedMethod error: " + t);
                    }
                }
            };

            int hooked = 0;
            for (String name : OPEN_METHODS) {
                try {
                    // hookAllMethods 会覆盖该名字的所有重载；不存在该名字时无副作用
                    java.util.Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(dbClass, name, callback);
                    if (set != null) {
                        hooked += set.size();
                    }
                } catch (Throwable t) {
                    safeWarn("hook " + name + " failed: " + t);
                }
            }

            // 只观察 message 表插入，用于发现群聊中「@我 + 关键词」的消息。
            // after hook 内只做轻量拷贝并交给后台线程，不阻塞插入、不修改 ContentValues。
            final XC_MethodHook insertCallback = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object[] args = param.args;
                        if (args == null || args.length < 3) {
                            return;
                        }
                        if (!"message".equals(args[0])) {
                            return;
                        }
                        if (!(args[2] instanceof android.content.ContentValues)) {
                            return;
                        }
                        android.content.ContentValues cv = (android.content.ContentValues) args[2];
                        try {
                            MentionWatcher.onMessageRow(cv);
                        } catch (Throwable t) {
                            XposedEntry.safeLog("mention watcher error: " + t);
                        }
                        try {
                            RevokeWatcher.onMessageRow(cv);
                        } catch (Throwable t) {
                            XposedEntry.safeLog("revoke watcher error: " + t);
                        }
                    } catch (Throwable t) {
                        XposedEntry.safeLog("insert hook error: " + t);
                    }
                }
            };
            try {
                java.util.Set<XC_MethodHook.Unhook> set =
                        XposedBridge.hookAllMethods(dbClass, "insertWithOnConflict", insertCallback);
                insertHooked = set != null && !set.isEmpty();
                safeWarn("WCDB insert hook installed: " + (set == null ? 0 : set.size()));
            } catch (Throwable t) {
                safeWarn("hook insertWithOnConflict failed: " + t);
            }

            openHookedCount = hooked;
            installStdSqlite(loader);
            installed = hooked > 0 || stdOpenHookedCount > 0;
            safeWarn("WCDB open hooks installed: " + hooked);
        }
    }

    private static void installStdSqlite(ClassLoader loader) {
        try {
            Class<?> stdClass = XposedHelpers.findClass("android.database.sqlite.SQLiteDatabase", loader);
            final XC_MethodHook cb = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object db = param.getResult();
                        if (db != null) {
                            String path = pathOf(db);
                            if (path != null && !path.isEmpty()) {
                                DbRegistry.offer(db, path);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            int std = 0;
            for (String name : OPEN_METHODS) {
                try {
                    java.util.Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(stdClass, name, cb);
                    if (set != null) {
                        std += set.size();
                    }
                } catch (Throwable ignored) {
                }
            }
            stdOpenHookedCount = std;
            safeWarn("std SQLite open hooks installed: " + std);
        } catch (Throwable t) {
            safeWarn("installStdSqlite failed: " + t);
        }
    }

    static boolean isWcdbClassFound() {
        return wcdbClassFound;
    }

    static int getStdOpenHookedCount() {
        return stdOpenHookedCount;
    }

    static String getLastError() {
        return lastError;
    }

    static boolean isInstalled() {
        return installed;
    }

    static int getOpenHookedCount() {
        return openHookedCount;
    }

    static boolean isInsertHooked() {
        return insertHooked;
    }

    static String pathOf(Object db) {
        try {
            Object p = XposedHelpers.callMethod(db, "getPath");
            return p instanceof String ? (String) p : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 兜底：通过 WCDB 的静态集合 sActiveDatabases 扫描当前所有活跃数据库。
     * 仅在收到查询请求时调用，不做轮询。
     */
    @SuppressWarnings("unchecked")
    static void scanActive() {
        ClassLoader loader = wechatLoader;
        if (loader == null) {
            return;
        }
        try {
            Class<?> dbClass = XposedHelpers.findClass(WCDB_DB_CLASS, loader);
            Object active = XposedHelpers.getStaticObjectField(dbClass, "sActiveDatabases");
            if (!(active instanceof Map)) {
                return;
            }
            Object[] keys;
            try {
                synchronized (active) {
                    keys = ((Map<Object, Object>) active).keySet().toArray();
                }
            } catch (Throwable t) {
                keys = ((Map<Object, Object>) active).keySet().toArray();
            }
            for (Object db : keys) {
                if (db == null) {
                    continue;
                }
                String path = pathOf(db);
                if (path != null && !path.isEmpty()) {
                    DbRegistry.offer(db, path);
                }
            }
        } catch (Throwable t) {
            safeWarn("scanActive failed: " + t);
        }
    }

    /**
     * 用于确认 open* 方法确实是静态方法（仅日志用途，便于排查版本差异）。
     */
    static boolean isStatic(Method m) {
        try {
            return java.lang.reflect.Modifier.isStatic(m.getModifiers());
        } catch (Throwable t) {
            return false;
        }
    }

    private static void safeWarn(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
