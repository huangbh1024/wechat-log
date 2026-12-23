package com.huangbh.wxlog;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 只 hook WCDB 的公开类：旧版 open* 静态方法，以及新版 core.Database / compat.SQLiteDatabase，
 * 在返回后拿到已解密、已打开的数据库实例。
 *
 * 为什么选这里：
 * 1. com.tencent.wcdb.database.SQLiteDatabase 是腾讯开源的 WCDB 类名，不被微信混淆；
 * 2. open* 的返回对象自带密钥，无需抓密钥、无需离线解密；
 * 3. after hook 不改变任何入参/返回值，异常全部吞掉，对微信行为零侵入；
 * 4. 微信 8.0.79 的 EnMicroMsg.db 走新版 WCDB 2.x API，旧版 open* 不会触发。
 */
final class WcdbHook {
    private WcdbHook() {}

    private static final String WCDB_DB_CLASS = "com.tencent.wcdb.database.SQLiteDatabase";
    private static final String WCDB_CORE_DB_CLASS = "com.tencent.wcdb.core.Database";
    private static final String WCDB_COMPAT_DB_CLASS = "com.tencent.wcdb.compat.SQLiteDatabase";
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
    private static volatile boolean wcdbCoreClassFound = false;
    private static volatile int coreHookedCount = 0;
    private static volatile int compatHookedCount = 0;

    // 运行时触发计数，用于诊断 hook 是否真的被调用（R8 内联会让命中的 hook 永不触发）
    private static final AtomicInteger oldOpenFired = new AtomicInteger();
    private static final AtomicInteger oldInsertFired = new AtomicInteger();
    private static final AtomicInteger oldCallFired = new AtomicInteger();
    private static final AtomicInteger coreCtorFired = new AtomicInteger();
    private static final AtomicInteger coreGetHandleFired = new AtomicInteger();
    private static final AtomicInteger compatCtorFired = new AtomicInteger();
    private static final AtomicInteger compatWrapFired = new AtomicInteger();
    private static final AtomicInteger compatCallFired = new AtomicInteger();
    private static final AtomicInteger compatInsertFired = new AtomicInteger();
    private static final AtomicInteger appOnCreateFired = new AtomicInteger();
    private static final AtomicInteger launcherCreateFired = new AtomicInteger();
    private static final AtomicInteger handleCallFired = new AtomicInteger();
    private static final AtomicInteger ormCallFired = new AtomicInteger();
    private static final AtomicInteger messageInsertSeen = new AtomicInteger();

    private static final Set<Object> SEEN_DBS =
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
    private static final Set<Object> WRAPPED_CORES =
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
    /**
     * 微信 8.x 用 Tinker 补丁 dex，真正的业务类由 TinkerClassLoader 加载，
     * 和 handleLoadPackage 时拿到的 lpparam.classLoader 不是同一个 ClassLoader，
     * 同一份类加载出的 Class 对象不同，所以必须按 ClassLoader 逐个装 hook。
     */
    private static final Set<ClassLoader> INSTALLED_LOADERS =
            Collections.newSetFromMap(new IdentityHashMap<ClassLoader, Boolean>());
    private static volatile boolean stdSqliteHooked = false;
    private static volatile String loaderNames = "";

    static void install(ClassLoader loader) {
        if (loader == null) {
            return;
        }
        synchronized (LOCK) {
            if (INSTALLED_LOADERS.contains(loader)) {
                return;
            }
            INSTALLED_LOADERS.add(loader);
            String name = loader.getClass().getName();
            loaderNames = loaderNames.isEmpty() ? name : loaderNames + "," + name;
            safeWarn("install hooks for loader: " + name);
            installLocked(loader);
        }
    }

    private static void installLocked(ClassLoader loader) {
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
                installWcdbCoreHooks(loader);
                installed = installed || stdOpenHookedCount > 0
                        || coreHookedCount > 0 || compatHookedCount > 0;
                return;
            }

            final XC_MethodHook callback = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    oldOpenFired.incrementAndGet();
                    try {
                        offerIfDatabase(param.getResult());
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

            // 观察 message 表插入：发现群聊里「@我 + 关键词」的消息（只读字段拷贝，不阻塞插入）
            final XC_MethodHook insertCallback = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    oldInsertFired.incrementAndGet();
                    dispatchMessageInsert(param.args);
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

            // 运行时兜底：这些方法体积大、不会被 R8 内联，查询/写入时会真正执行。
            // 用 thisObject 拿到活的 SQLiteDatabase 实例，避免 open* 被内联后完全抓不到。
            final XC_MethodHook oldUseHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    oldCallFired.incrementAndGet();
                    offerIfDatabase(param.thisObject);
                }
            };
            for (String m : new String[]{"rawQuery", "query", "compileStatement",
                    "insertWithOnConflict", "execSQL"}) {
                try {
                    XposedBridge.hookAllMethods(dbClass, m, oldUseHook);
                } catch (Throwable t) {
                    safeWarn("hook old " + m + " failed: " + t);
                }
            }

            openHookedCount = hooked;
            installStdSqlite(loader);
            installWcdbCoreHooks(loader);
            installed = installed || hooked > 0 || stdOpenHookedCount > 0
                    || coreHookedCount > 0 || compatHookedCount > 0;
            safeWarn("WCDB open hooks installed: " + hooked);
    }

    /**
     * 新版 WCDB（WCDB 2.x）API：com.tencent.wcdb.core.Database 构造时直接持有数据库路径，
     * com.tencent.wcdb.compat.SQLiteDatabase 是它面向 Android Cursor 的包装（有 rawQuery/getPath）。
     *
     * 微信 8.0.79 的 EnMicroMsg.db 走的是这条链路（core.Database.<init> -> compat.SQLiteDatabase.wrap），
     * 不会调用旧版 com.tencent.wcdb.database.SQLiteDatabase.open*，所以只 hook 旧 API 拿不到消息库。
     * 这两个类都是 WCDB 的公开类名（非混淆），不涉及任何 com.tencent.mm.* 业务类。
     */
    private static void installWcdbCoreHooks(ClassLoader loader) {
        Class<?> coreClass = null;
        Class<?> compatClass = null;
        try {
            coreClass = XposedHelpers.findClass(WCDB_CORE_DB_CLASS, loader);
            wcdbCoreClassFound = true;
        } catch (Throwable t) {
            safeWarn("WCDB core Database class not found: " + t);
        }
        try {
            compatClass = XposedHelpers.findClass(WCDB_COMPAT_DB_CLASS, loader);
        } catch (Throwable t) {
            safeWarn("WCDB compat SQLiteDatabase class not found: " + t);
        }

        int coreHooked = 0;
        int compatHooked = 0;

        if (compatClass != null) {
            final XC_MethodHook offerCtor = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    compatCtorFired.incrementAndGet();
                    offerIfDatabase(param.thisObject);
                }
            };
            try {
                java.util.Set<XC_MethodHook.Unhook> set =
                        XposedBridge.hookAllConstructors(compatClass, offerCtor);
                compatHooked += set == null ? 0 : set.size();
            } catch (Throwable t) {
                safeWarn("hook compat SQLiteDatabase ctor failed: " + t);
            }
            try {
                java.lang.reflect.Method wrap = null;
                for (java.lang.reflect.Method m : compatClass.getDeclaredMethods()) {
                    if ("wrap".equals(m.getName()) && m.getParameterCount() == 1) {
                        wrap = m;
                        break;
                    }
                }
                if (wrap != null) {
                    XposedBridge.hookMethod(wrap, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            compatWrapFired.incrementAndGet();
                            offerIfDatabase(param.getResult());
                        }
                    });
                    compatHooked++;
                }
            } catch (Throwable t) {
                safeWarn("hook compat SQLiteDatabase.wrap failed: " + t);
            }
            // 新 API 的写入最终走 compat.SQLiteDatabase.insertWithOnConflict，在这里观察 message 表插入
            try {
                java.util.Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(
                        compatClass, "insertWithOnConflict", new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                compatInsertFired.incrementAndGet();
                                dispatchMessageInsert(param.args);
                                offerIfDatabase(param.thisObject);
                            }
                        });
                compatHooked += set == null ? 0 : set.size();
            } catch (Throwable t) {
                safeWarn("hook compat insertWithOnConflict failed: " + t);
            }
            // 运行时兜底：compat 的查询/写入方法不会被内联，thisObject 就是 compat 包装对象
            final XC_MethodHook compatUseHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    compatCallFired.incrementAndGet();
                    offerIfDatabase(param.thisObject);
                }
            };
            for (String m : new String[]{"rawQuery", "query", "compileStatement", "execSQL"}) {
                try {
                    java.util.Set<XC_MethodHook.Unhook> set =
                            XposedBridge.hookAllMethods(compatClass, m, compatUseHook);
                    compatHooked += set == null ? 0 : set.size();
                } catch (Throwable t) {
                    safeWarn("hook compat " + m + " failed: " + t);
                }
            }
        }

        if (coreClass != null) {
            final Class<?> compatRef = compatClass;
            XC_MethodHook coreCtor = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    coreCtorFired.incrementAndGet();
                    tryCaptureCore(param.thisObject, compatRef);
                }
            };
            try {
                java.util.Set<XC_MethodHook.Unhook> set =
                        XposedBridge.hookAllConstructors(coreClass, coreCtor);
                coreHooked = set == null ? 0 : set.size();
            } catch (Throwable t) {
                safeWarn("hook core Database ctors failed: " + t);
            }
            // 运行时兜底：Handle 获取（每次查询都会走），thisObject 是 core.Database
            try {
                XposedBridge.hookAllMethods(coreClass, "getHandle", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        coreGetHandleFired.incrementAndGet();
                        tryCaptureCore(param.thisObject, compatRef);
                    }
                });
            } catch (Throwable t) {
                safeWarn("hook core getHandle failed: " + t);
            }
        }

        // 再补一层：微信 8.0.79 的 message 存储（com.tencent.mm.storage.f9）用 WCDB 的
        // Handle / HandleORMOperation（winq / chaincall）访问数据库，Handle 上能取回 Database。
        try {
            Class<?> handleClass = XposedHelpers.findClass("com.tencent.wcdb.core.Handle", loader);
            final Class<?> compatRef = compatClass;
            final XC_MethodHook handleHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    handleCallFired.incrementAndGet();
                    tryCaptureFromHandle(param.thisObject, compatRef);
                }
            };
            for (String m : new String[]{"preparedWithMainStatement", "prepareNewStatement",
                    "getOrCreatePreparedStatement", "executeSQL", "getChanges", "getTotalChanges"}) {
                try {
                    XposedBridge.hookAllMethods(handleClass, m, handleHook);
                } catch (Throwable t) {
                    safeWarn("hook Handle " + m + " failed: " + t);
                }
            }
        } catch (Throwable t) {
            safeWarn("Handle probes failed: " + t);
        }

        try {
            Class<?> ormClass = XposedHelpers.findClass("com.tencent.wcdb.core.HandleORMOperation", loader);
            final Class<?> compatRef = compatClass;
            final XC_MethodHook ormHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    ormCallFired.incrementAndGet();
                    tryCaptureFromHandle(param.thisObject, compatRef);
                }
            };
            for (String m : new String[]{"getTable", "prepareSelect", "createTable", "tableExist"}) {
                try {
                    XposedBridge.hookAllMethods(ormClass, m, ormHook);
                } catch (Throwable t) {
                    safeWarn("hook HandleORMOperation " + m + " failed: " + t);
                }
            }
        } catch (Throwable t) {
            safeWarn("HandleORMOperation probes failed: " + t);
        }

        // 探针：验证本环境里「应用自身的类」上的 hook 是否会被调用
        try {
            Class<?> launcher = XposedHelpers.findClass("com.tencent.mm.ui.LauncherUI", loader);
            XposedBridge.hookAllMethods(launcher, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    launcherCreateFired.incrementAndGet();
                }
            });
        } catch (Throwable t) {
            safeWarn("LauncherUI probe failed: " + t);
        }

        coreHookedCount = coreHooked;
        compatHookedCount = compatHooked;
        if (coreHooked > 0 || compatHooked > 0) {
            safeWarn("WCDB core/compat hooks installed: core=" + coreHooked
                    + ", compat=" + compatHooked);
        }
    }

    private static void offerIfDatabase(Object db) {
        try {
            if (db == null) {
                return;
            }
            synchronized (SEEN_DBS) {
                if (SEEN_DBS.contains(db)) {
                    return;
                }
            }
            String path = pathOf(db);
            if (path != null && !path.isEmpty()) {
                synchronized (SEEN_DBS) {
                    SEEN_DBS.add(db);
                }
                DbRegistry.offer(db, path);
            }
        } catch (Throwable t) {
            safeWarn("offer db failed: " + t);
        }
    }

    private static void tryCaptureCore(Object coreDb, Class<?> compatClass) {
        try {
            if (coreDb == null || compatClass == null) {
                return;
            }
            synchronized (WRAPPED_CORES) {
                if (!WRAPPED_CORES.add(coreDb)) {
                    return;
                }
            }
            String path = pathOf(coreDb);
            if (path == null || path.isEmpty()) {
                return;
            }
            Object wrapper = XposedHelpers.callStaticMethod(compatClass, "wrap", coreDb);
            if (wrapper != null) {
                DbRegistry.offer(wrapper, path);
            }
        } catch (Throwable t) {
            safeWarn("tryCaptureCore failed: " + t);
        }
    }

    private static void tryCaptureFromHandle(Object obj, Class<?> compatClass) {
        try {
            if (obj == null) {
                return;
            }
            Object db = obj;
            try {
                Object got = XposedHelpers.callMethod(obj, "getDatabase");
                if (got != null) {
                    db = got;
                }
            } catch (Throwable ignored) {
            }
            tryCaptureCore(db, compatClass);
        } catch (Throwable t) {
            safeWarn("tryCaptureFromHandle failed: " + t);
        }
    }

    static void markAppOnCreate() {
        appOnCreateFired.incrementAndGet();
    }

    private static void dispatchMessageInsert(Object[] args) {
        try {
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
            int n = messageInsertSeen.incrementAndGet();
            if (n <= 5) {
                XposedEntry.safeLog("message insert observed #" + n
                        + ": talker=" + cv.getAsString("talker")
                        + " type=" + cv.get("type")
                        + " isSend=" + cv.get("isSend"));
            }
            SummaryImageStore.onMessageRow(cv);
            MentionWatcher.onMessageRow(cv);
        } catch (Throwable t) {
            XposedEntry.safeLog("mention watcher error: " + t);
        }
    }

    private static void installStdSqlite(ClassLoader loader) {
        if (stdSqliteHooked) {
            return;
        }
        stdSqliteHooked = true;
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

    static boolean isWcdbCoreClassFound() {
        return wcdbCoreClassFound;
    }

    static int getCoreHookedCount() {
        return coreHookedCount;
    }

    static int getCompatHookedCount() {
        return compatHookedCount;
    }

    static int getOldOpenFired() {
        return oldOpenFired.get();
    }

    static int getOldInsertFired() {
        return oldInsertFired.get();
    }

    static int getOldCallFired() {
        return oldCallFired.get();
    }

    static int getCoreCtorFired() {
        return coreCtorFired.get();
    }

    static int getCoreGetHandleFired() {
        return coreGetHandleFired.get();
    }

    static int getCompatCtorFired() {
        return compatCtorFired.get();
    }

    static int getCompatWrapFired() {
        return compatWrapFired.get();
    }

    static int getCompatCallFired() {
        return compatCallFired.get();
    }

    static int getCompatInsertFired() {
        return compatInsertFired.get();
    }

    static int getAppOnCreateFired() {
        return appOnCreateFired.get();
    }

    static int getLauncherCreateFired() {
        return launcherCreateFired.get();
    }

    static int getHandleCallFired() {
        return handleCallFired.get();
    }

    static int getOrmCallFired() {
        return ormCallFired.get();
    }

    static String getLoaderNames() {
        return loaderNames;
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
