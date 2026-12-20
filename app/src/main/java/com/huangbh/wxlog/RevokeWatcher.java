package com.huangbh.wxlog;

import android.app.AndroidAppHelper;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XposedBridge;

/**
 * 留痕式防撤回（运行在微信进程内）。
 *
 * 不拦截、不修改微信的撤回处理，只做两件事：
 * 1. 在 message 表插入普通消息时，把消息快照放进一个有界内存缓存（LRU，最多 800 条）；
 * 2. 当插入 type=10000 且 content 含 revokemsg 的系统消息时，解析 newmsgid / msgid，
 *    优先从内存缓存找原文，找不到再查数据库；拿到后把原文广播给模块 APP 归档。
 *
 * 稳定性：insert after hook 里只做字段拷贝/缓存写入（快），XML 解析、查库、查联系人、
 * 发广播都在单独后台线程完成；任何异常都吞掉，不影响微信撤回流程。
 */
final class RevokeWatcher {
    private RevokeWatcher() {}

    private static final int MAX_CACHE = 800;
    private static final int MAX_CONTENT_CHARS = 20_000;

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wxlog-revoke");
        t.setDaemon(true);
        return t;
    });

    private static final Object CACHE_LOCK = new Object();
    private static final LinkedHashMap<Long, Snap> BY_SVR = new LinkedHashMap<>();
    private static final LinkedHashMap<Long, Snap> BY_ID = new LinkedHashMap<>();

    private static final Object DEDUPE_LOCK = new Object();
    private static final LinkedHashMap<String, Boolean> RECENT_REVOKES =
            new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 300;
                }
            };

    private static final class Snap {
        String talker;
        String content;
        int type;
        int isSend;
        long createTime;
        long msgId;
        long msgSvrId;
    }

    /**
     * 由 WcdbHook 的 insertWithOnConflict after hook 同步调用。
     * 这里必须尽量快：普通消息只进内存缓存；撤回系统消息只拷贝字段并提交后台任务。
     */
    static void onMessageRow(ContentValues v) {
        try {
            if (v == null) {
                return;
            }
            String talker = v.getAsString("talker");
            String content = v.getAsString("content");
            if (talker == null || talker.isEmpty() || content == null) {
                return;
            }
            Integer typeBox = v.getAsInteger("type");
            int type = typeBox == null ? 0 : typeBox;

            if (type == 10000 && content.contains("revokemsg")) {
                Integer isSendBox = v.getAsInteger("isSend");
                Long createTimeBox = v.getAsLong("createTime");
                Long msgIdBox = v.getAsLong("msgId");
                Long msgSvrIdBox = v.getAsLong("msgSvrId");
                final String fTalker = talker;
                final String fContent = content;
                final long fCreate = createTimeBox == null ? 0L : createTimeBox;
                final long fMsgId = msgIdBox == null ? 0L : msgIdBox;
                final long fSvrId = msgSvrIdBox == null ? 0L : msgSvrIdBox;
                EXECUTOR.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleRevoke(fTalker, fContent, fCreate, fMsgId, fSvrId);
                    }
                });
                return;
            }

            // 普通消息：写入有界内存缓存
            if (type == 10000) {
                return;
            }
            Snap s = new Snap();
            s.talker = talker;
            s.content = content.length() > MAX_CONTENT_CHARS
                    ? content.substring(0, MAX_CONTENT_CHARS) : content;
            s.type = type;
            Integer isSendBox = v.getAsInteger("isSend");
            s.isSend = isSendBox == null ? 0 : isSendBox;
            Long ct = v.getAsLong("createTime");
            s.createTime = ct == null ? 0L : ct;
            Long mid = v.getAsLong("msgId");
            s.msgId = mid == null ? 0L : mid;
            Long sid = v.getAsLong("msgSvrId");
            s.msgSvrId = sid == null ? 0L : sid;
            cachePut(s);
        } catch (Throwable t) {
            log("onMessageRow error: " + t);
        }
    }

    private static void cachePut(Snap s) {
        if (s.msgSvrId == 0L && s.msgId == 0L) {
            return;
        }
        synchronized (CACHE_LOCK) {
            if (s.msgSvrId != 0L) {
                BY_SVR.remove(s.msgSvrId);
                BY_SVR.put(s.msgSvrId, s);
            }
            if (s.msgId != 0L) {
                BY_ID.remove(s.msgId);
                BY_ID.put(s.msgId, s);
            }
            while (BY_SVR.size() > MAX_CACHE) {
                Iterator<Map.Entry<Long, Snap>> it = BY_SVR.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                Snap old = it.next().getValue();
                it.remove();
                if (old.msgId != 0L && BY_ID.get(old.msgId) == old) {
                    BY_ID.remove(old.msgId);
                }
            }
            while (BY_ID.size() > MAX_CACHE) {
                Iterator<Map.Entry<Long, Snap>> it = BY_ID.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                Snap old = it.next().getValue();
                it.remove();
                if (old.msgSvrId != 0L && BY_SVR.get(old.msgSvrId) == old) {
                    BY_SVR.remove(old.msgSvrId);
                }
            }
        }
    }

    private static void handleRevoke(String sysTalker, String sysContent,
                                     long sysCreateTime, long sysMsgId, long sysMsgSvrId) {
        try {
            long newMsgId = parseLong(tagValue(sysContent, "newmsgid"));
            long oldMsgId = parseLong(tagValue(sysContent, "msgid"));
            if (newMsgId == 0L && oldMsgId == 0L) {
                return;
            }
            String session = tagValue(sysContent, "session");
            String talker = sysTalker;
            if ((talker == null || talker.isEmpty()) && session != null && !session.isEmpty()) {
                talker = session;
            }
            if (talker == null || talker.isEmpty()) {
                return;
            }
            String replaceMsg = tagValue(sysContent, "replacemsg");

            String dedupeKey = talker + "|" + newMsgId + "|" + oldMsgId;
            synchronized (DEDUPE_LOCK) {
                if (RECENT_REVOKES.containsKey(dedupeKey)) {
                    return;
                }
                RECENT_REVOKES.put(dedupeKey, Boolean.TRUE);
            }

            Snap snap = null;
            synchronized (CACHE_LOCK) {
                if (newMsgId != 0L) {
                    snap = BY_SVR.get(newMsgId);
                }
                if (snap == null && oldMsgId != 0L) {
                    snap = BY_ID.get(oldMsgId);
                }
            }
            Object db = findMessageDb();
            if (snap == null && db != null) {
                snap = queryDb(db, newMsgId, oldMsgId);
            }
            if (snap == null) {
                // 没拿到原文（例如模块启用前就存在的消息且缓存未命中），不打扰用户
                return;
            }

            String body = snap.content == null ? "" : snap.content;
            String sender = "";
            String senderName = "";
            boolean isGroup = talker.endsWith("@chatroom");
            if (snap.isSend == 1) {
                sender = "self";
                senderName = "我";
            } else if (isGroup) {
                int idx = body.indexOf(":\n");
                if (idx > 0 && idx <= 64 && snap.type != 10000) {
                    sender = body.substring(0, idx);
                    body = body.substring(idx + 2);
                }
                senderName = lookupName(db, sender);
                if (senderName.isEmpty()) {
                    senderName = sender;
                }
            } else {
                sender = talker;
                senderName = lookupName(db, talker);
                if (senderName.isEmpty()) {
                    senderName = talker;
                }
            }
            String talkerName = lookupName(db, talker);
            if (talkerName.isEmpty()) {
                talkerName = talker;
            }
            if (body.length() > MAX_CONTENT_CHARS) {
                body = body.substring(0, MAX_CONTENT_CHARS);
            }
            long ts = normalizeSeconds(snap.createTime);

            Context ctx = ReceiverRegistrar.getAppContext();
            if (ctx == null) {
                try {
                    ctx = AndroidAppHelper.currentApplication();
                } catch (Throwable ignored) {
                }
            }
            if (ctx == null) {
                return;
            }
            Intent i = new Intent(Config.ACTION_REVOKED);
            i.setPackage(Config.MODULE_PACKAGE);
            i.putExtra("token", Config.TOKEN);
            i.putExtra("talker", talker);
            i.putExtra("talkerName", talkerName);
            i.putExtra("sender", sender);
            i.putExtra("senderName", senderName);
            i.putExtra("type", snap.type);
            i.putExtra("content", body);
            i.putExtra("eventTs", ts);
            i.putExtra("msgSvrId", newMsgId != 0L ? newMsgId : snap.msgSvrId);
            i.putExtra("msgId", oldMsgId != 0L ? oldMsgId : snap.msgId);
            i.putExtra("revokedAt", System.currentTimeMillis());
            i.putExtra("replaceMsg", replaceMsg == null ? "" : replaceMsg);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            log("handleRevoke error: " + t);
        }
    }

    private static Snap queryDb(Object db, long svrId, long msgId) {
        try {
            if (svrId != 0L) {
                Snap s = queryOne(db, "SELECT * FROM message WHERE msgSvrId = ? LIMIT 1",
                        new String[]{String.valueOf(svrId)});
                if (s != null) {
                    return s;
                }
            }
            if (msgId != 0L) {
                return queryOne(db, "SELECT * FROM message WHERE msgId = ? LIMIT 1",
                        new String[]{String.valueOf(msgId)});
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Snap queryOne(Object db, String sql, String[] args) {
        try (RefCursor c = RefCursor.query(db, sql, args)) {
            if (c.moveToNext()) {
                Snap s = new Snap();
                s.talker = c.getString("talker");
                s.content = c.getString("content");
                s.type = c.getInt("type");
                s.isSend = c.getInt("isSend");
                s.createTime = c.getLong("createTime");
                s.msgId = c.getLong("msgId");
                s.msgSvrId = c.getLong("msgSvrId");
                if (s.talker != null && s.content != null) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String lookupName(Object db, String username) {
        if (db == null || username == null || username.isEmpty()) {
            return "";
        }
        try (RefCursor c = RefCursor.query(db,
                "SELECT * FROM rcontact WHERE username = ? LIMIT 1", new String[]{username})) {
            if (c.moveToNext()) {
                String remark = c.getString("conRemark");
                String nick = c.getString("nickname");
                String alias = c.getString("alias");
                if (remark != null && !remark.isEmpty()) {
                    return remark;
                }
                if (nick != null && !nick.isEmpty()) {
                    return nick;
                }
                if (alias != null && !alias.isEmpty()) {
                    return alias;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static Object findMessageDb() {
        Object fallback = null;
        for (Map.Entry<String, Object> e : DbRegistry.snapshot()) {
            String p = e.getKey().toLowerCase(Locale.ROOT);
            if (p.contains("enmicromsg") || p.contains("/message/") || p.contains("message_")) {
                return e.getValue();
            }
            if (fallback == null && (p.contains("com.tencent.mm") || p.contains("/micromsg/"))) {
                fallback = e.getValue();
            }
        }
        return fallback;
    }

    private static String tagValue(String xml, String tag) {
        if (xml == null) {
            return null;
        }
        String open = "<" + tag + ">";
        int s = xml.indexOf(open);
        if (s < 0) {
            return null;
        }
        s += open.length();
        int e = xml.indexOf("</" + tag + ">", s);
        if (e < 0) {
            return null;
        }
        String v = xml.substring(s, e).trim();
        if (v.startsWith("<![CDATA[")) {
            v = v.substring(9);
        }
        if (v.endsWith("]]>")) {
            v = v.substring(0, v.length() - 3);
        }
        return v.trim();
    }

    private static long parseLong(String s) {
        if (s == null || s.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static long normalizeSeconds(long t) {
        if (t <= 0) {
            return System.currentTimeMillis() / 1000L;
        }
        if (t > 100_000_000_000L) {
            return t / 1000L;
        }
        return t;
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
