package com.huangbh.wxlog;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 缓存通过 hook 捕获到的 WCDB SQLiteDatabase 实例（按数据库路径索引）。
 * 只持有引用，不主动打开/关闭或修改数据库。
 */
final class DbRegistry {
    private DbRegistry() {}

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Object> DBS = new LinkedHashMap<>();

    static void offer(Object db, String path) {
        if (db == null || path == null) {
            return;
        }
        String key = normalize(path);
        synchronized (LOCK) {
            DBS.put(key, db);
        }
        // 首次拿到 DB 时尝试注册查询广播接收器（应用上下文此时一般已就绪）
        ReceiverRegistrar.ensureRegistered();
    }

    static List<Map.Entry<String, Object>> snapshot() {
        // 查询前用 sActiveDatabases 兜底刷新一次（通常为空操作，开销很小）
        WcdbHook.scanActive();
        synchronized (LOCK) {
            List<Map.Entry<String, Object>> out = new ArrayList<>(DBS.size());
            for (Map.Entry<String, Object> e : DBS.entrySet()) {
                out.add(new AbstractMap.SimpleImmutableEntry<>(e.getKey(), e.getValue()));
            }
            return out;
        }
    }

    static void drop(String path, Object db) {
        if (path == null) {
            return;
        }
        synchronized (LOCK) {
            Object cur = DBS.get(normalize(path));
            if (cur == db) {
                DBS.remove(normalize(path));
            }
        }
    }

    static int size() {
        synchronized (LOCK) {
            return DBS.size();
        }
    }

    static String normalize(String path) {
        return path.replace('\\', '/');
    }
}
