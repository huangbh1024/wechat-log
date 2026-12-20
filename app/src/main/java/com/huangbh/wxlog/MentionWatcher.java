package com.huangbh.wxlog;

import android.app.AndroidAppHelper;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XposedBridge;

/**
 * 运行在微信进程内：观察新写入 message 表的群聊文本消息，
 * 仅当消息「@了我」（按本人 wxid / 昵称 / 备注 / alias 匹配，或 msgSource 含本人 wxid）
 * 时，把一条轻量事件广播给模块 APP。
 *
 * 稳定性约束：
 * - 在 insert after hook 里只做字段拷贝 + 提交任务，不做数据库查询、不发广播；
 * - 所有匹配与查库都在单线程后台执行；
 * - 只读，不修改消息内容，不阻止/延迟消息落库；
 * - 非群聊、非文本、自己发的、内容不含 '@' 的消息直接丢弃。
 */
final class MentionWatcher {
    private MentionWatcher() {}

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wxlog-mention");
        t.setDaemon(true);
        return t;
    });

    private static final Object RECENT_LOCK = new Object();
    private static final LinkedHashMap<String, Boolean> RECENT = new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 300;
        }
    };

    private static final Object ID_LOCK = new Object();
    private static final long ID_TTL_MS = 5 * 60 * 1000L;
    private static long idLoadedAt = 0L;
    private static String selfWxid = "";
    private static List<String> selfNames = new ArrayList<>();

    static void onMessageRow(ContentValues v) {
        try {
            if (v == null) {
                return;
            }
            final String talker = v.getAsString("talker");
            if (talker == null || !talker.endsWith("@chatroom")) {
                return;
            }
            Integer isSend = v.getAsInteger("isSend");
            if (isSend == null || isSend != 0) {
                return;
            }
            Integer type = v.getAsInteger("type");
            if (type == null || type != 1) {
                return;
            }
            final String content = v.getAsString("content");
            if (content == null || content.indexOf('@') < 0) {
                return;
            }
            final String msgSource = v.getAsString("msgSource");
            Long msgIdBox = v.getAsLong("msgId");
            Long createTimeBox = v.getAsLong("createTime");
            final long msgId = msgIdBox == null ? 0L : msgIdBox;
            final long createTime = createTimeBox == null ? 0L : createTimeBox;

            EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    process(talker, content, msgSource, msgId, createTime);
                }
            });
        } catch (Throwable t) {
            log("onMessageRow error: " + t);
        }
    }

    private static void process(String talker, String content, String msgSource,
                                long msgId, long createTime) {
        try {
            String dedupeKey = talker + "|" + msgId + "|" + createTime + "|" + content.hashCode();
            synchronized (RECENT_LOCK) {
                if (RECENT.containsKey(dedupeKey)) {
                    return;
                }
                RECENT.put(dedupeKey, Boolean.TRUE);
            }

            String sender = "";
            String body = content;
            int idx = content.indexOf(":\n");
            if (idx > 0 && idx <= 64) {
                sender = content.substring(0, idx);
                body = content.substring(idx + 2);
            }
            if (body.indexOf('@') < 0) {
                return;
            }

            if (!loadIdentitiesIfNeeded()) {
                return;
            }
            String wxid;
            List<String> names;
            synchronized (ID_LOCK) {
                wxid = selfWxid;
                names = new ArrayList<>(selfNames);
            }

            boolean matched = false;
            for (String name : names) {
                if (name != null && !name.isEmpty() && body.contains("@" + name)) {
                    matched = true;
                    break;
                }
            }
            if (!matched && wxid != null && !wxid.isEmpty()
                    && msgSource != null && msgSource.contains(wxid)) {
                matched = true;
            }
            if (!matched) {
                return;
            }

            Object db = findMessageDb();
            String talkerName = lookupName(db, talker);
            long ts = normalizeSeconds(createTime);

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
            Intent i = new Intent(Config.ACTION_MENTION);
            i.setPackage(Config.MODULE_PACKAGE);
            i.putExtra("token", Config.TOKEN);
            i.putExtra("talker", talker);
            i.putExtra("talkerName", talkerName);
            i.putExtra("sender", sender);
            i.putExtra("content", body);
            i.putExtra("eventTs", ts);
            i.putExtra("msgId", msgId);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            log("process error: " + t);
        }
    }

    private static long normalizeSeconds(long t) {
        if (t <= 0) {
            return System.currentTimeMillis() / 1000L;
        }
        // 兼容毫秒级时间戳
        if (t > 100_000_000_000L) {
            return t / 1000L;
        }
        return t;
    }

    private static boolean loadIdentitiesIfNeeded() {
        synchronized (ID_LOCK) {
            long now = System.currentTimeMillis();
            if (!selfNames.isEmpty() && now - idLoadedAt < ID_TTL_MS) {
                return true;
            }
        }
        Object db = findMessageDb();
        if (db == null) {
            return false;
        }
        String wxid = "";
        String nickname = "";
        try (RefCursor c = RefCursor.query(db, "SELECT id, value FROM userinfo", null)) {
            while (c.moveToNext()) {
                int id = c.getInt("id");
                String value = c.getString("value");
                if (value == null || value.isEmpty()) {
                    continue;
                }
                if (id == 2) {
                    wxid = value;
                } else if (id == 4) {
                    nickname = value;
                }
            }
        } catch (Throwable ignored) {
        }
        List<String> names = new ArrayList<>();
        addName(names, nickname);
        addName(names, wxid);
        if (!wxid.isEmpty()) {
            try (RefCursor c = RefCursor.query(db,
                    "SELECT * FROM rcontact WHERE username = ? LIMIT 1", new String[]{wxid})) {
                if (c.moveToNext()) {
                    addName(names, c.getString("conRemark"));
                    addName(names, c.getString("nickname"));
                    addName(names, c.getString("alias"));
                }
            } catch (Throwable ignored) {
            }
        }
        synchronized (ID_LOCK) {
            selfWxid = wxid;
            selfNames = names;
            idLoadedAt = System.currentTimeMillis();
        }
        return !names.isEmpty();
    }

    private static void addName(List<String> names, String name) {
        if (name != null && !name.isEmpty() && !names.contains(name)) {
            names.add(name);
        }
    }

    private static Object findMessageDb() {
        Object fallback = null;
        for (Map.Entry<String, Object> e : DbRegistry.snapshot()) {
            String p = e.getKey().toLowerCase(java.util.Locale.ROOT);
            if (p.contains("enmicromsg") || p.contains("/message/") || p.contains("message_")) {
                return e.getValue();
            }
            if (fallback == null && (p.contains("com.tencent.mm") || p.contains("/micromsg/"))) {
                fallback = e.getValue();
            }
        }
        return fallback;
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
        return username;
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
