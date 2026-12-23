package com.huangbh.wxlog;

import java.io.Closeable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * 对 WCDB Cursor（com.tencent.wcdb.Cursor，不是 android.database.Cursor）
 * 的反射封装。因为 WCDB 是腾讯 fork 的 SQLite 实现，不能直接强转为
 * android.database.Cursor，所以全部通过反射调用。
 */
final class RefCursor implements Closeable {
    private final Object cursor;
    private final Class<?> cls;

    private Method mNext;
    private Method mColIndex;
    private Method mIsNull;
    private Method mGetString;
    private Method mGetBlob;
    private Method mGetLong;
    private Method mGetInt;
    private Method mClose;

    private RefCursor(Object cursor) {
        this.cursor = cursor;
        this.cls = cursor.getClass();
    }

    /**
     * 调用 db.rawQuery(sql, args)。args 传 null 表示无绑定参数。
     */
    static RefCursor query(Object db, String sql, String[] args) throws Exception {
        if (db == null) {
            throw new IllegalArgumentException("db == null");
        }
        Method raw = null;
        for (Method m : db.getClass().getMethods()) {
            if (!"rawQuery".equals(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == String.class && p[1].isArray()) {
                raw = m;
                break;
            }
        }
        if (raw == null) {
            throw new NoSuchMethodException("WCDB rawQuery(String, ?[]) not found");
        }
        raw.setAccessible(true);
        Object cur;
        try {
            cur = raw.invoke(db, sql, (Object) args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new RuntimeException(cause == null ? e : cause);
        }
        if (cur == null) {
            throw new IllegalStateException("rawQuery returned null");
        }
        return new RefCursor(cur);
    }

    boolean moveToNext() {
        if (mNext == null) {
            mNext = find("moveToNext");
        }
        Object r = invoke(mNext, cursor);
        return r instanceof Boolean && (Boolean) r;
    }

    private int index(String col) {
        if (mColIndex == null) {
            mColIndex = findWithArg("getColumnIndex", String.class);
            if (mColIndex == null) {
                mColIndex = findWithArg("getColumnIndexOrThrow", String.class);
            }
        }
        if (mColIndex == null) {
            return -1;
        }
        Object r = invoke(mColIndex, cursor, col);
        return r instanceof Integer ? (Integer) r : -1;
    }

    String[] getColumnNames() {
        try {
            Method m = cls.getMethod("getColumnNames");
            Object r = invoke(m, cursor);
            return r instanceof String[] ? (String[]) r : new String[0];
        } catch (Throwable t) {
            return new String[0];
        }
    }

    boolean hasColumn(String col) {
        try {
            return index(col) >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isNull(int i) {
        if (mIsNull == null) {
            mIsNull = findWithArg("isNull", int.class);
        }
        if (mIsNull == null) {
            return true;
        }
        Object r = invoke(mIsNull, cursor, i);
        return !(r instanceof Boolean) || (Boolean) r;
    }

    String getString(String col) {
        int i = index(col);
        if (i < 0 || isNull(i)) {
            return null;
        }
        if (mGetString == null) {
            mGetString = findWithArg("getString", int.class);
            if (mGetString == null) {
                return null;
            }
        }
        Object r = invoke(mGetString, cursor, i);
        return r == null ? null : r.toString();
    }

    byte[] getBlob(String col) {
        int i = index(col);
        if (i < 0 || isNull(i)) {
            return null;
        }
        if (mGetBlob == null) {
            mGetBlob = findWithArg("getBlob", int.class);
        }
        if (mGetBlob == null) {
            return null;
        }
        Object r = invoke(mGetBlob, cursor, i);
        return r instanceof byte[] ? (byte[]) r : null;
    }

    long getLong(String col) {
        int i = index(col);
        if (i < 0 || isNull(i)) {
            return 0L;
        }
        if (mGetLong == null) {
            mGetLong = findWithArg("getLong", int.class);
            if (mGetLong == null) {
                return 0L;
            }
        }
        Object r = invoke(mGetLong, cursor, i);
        return r instanceof Number ? ((Number) r).longValue() : 0L;
    }

    int getInt(String col) {
        int i = index(col);
        if (i < 0 || isNull(i)) {
            return 0;
        }
        if (mGetInt == null) {
            mGetInt = findWithArg("getInt", int.class);
        }
        if (mGetInt == null) {
            return (int) getLong(col);
        }
        Object r = invoke(mGetInt, cursor, i);
        return r instanceof Number ? ((Number) r).intValue() : 0;
    }

    private Method find(String name) {
        try {
            return cls.getMethod(name);
        } catch (Throwable ignored) {
        }
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 0) {
                return m;
            }
        }
        throw new IllegalStateException("Cursor method not found: " + name);
    }

    private Method findWithArg(String name, Class<?> argType) {
        try {
            return cls.getMethod(name, argType);
        } catch (Throwable ignored) {
        }
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1) {
                return m;
            }
        }
        return null;
    }

    private static Object invoke(Method m, Object target, Object... args) {
        if (m == null) {
            throw new IllegalStateException("method == null");
        }
        try {
            m.setAccessible(true);
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw new RuntimeException(cause == null ? e : cause);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    @Override
    public void close() {
        try {
            if (mClose == null) {
                mClose = find("close");
            }
            invoke(mClose, cursor);
        } catch (Throwable ignored) {
        }
    }
}
