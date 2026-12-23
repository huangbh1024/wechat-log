package com.huangbh.wxlog;

import android.content.ContentValues;
import android.content.Context;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 运行在微信进程内：观察新写入 message 表的群聊文本消息，命中「有人 @我 + 包含关键词」
 * 时直接触发自动总结，并把生成的日报图片用微信自己的 SendImgProxyUI 发回该群。
 *
 * 触发前还会：① 校验发送者是否为本账号好友（不是好友就回一条文本说明，不总结）；
 * ② 从消息正文里识别时间（今天/昨天/12月20日下午2点到4点/最近两小时…），只总结该时间段；
 * ③ 把触发消息本身和自己发过的总结图片从聊天记录里过滤掉（SummaryTask 里做）。
 *
 * 稳定性约束：
 * - 在 insert after hook 里只做字段拷贝 + 提交任务，不做数据库查询、不发任何请求；
 * - 所有匹配、查库、AI 调用都在后台单线程执行；
 * - 只读数据库，不修改消息内容，不阻止/延迟消息落库；
 * - 非群聊、非文本、自己发的、内容不含 '@' 的消息直接丢弃。
 */
final class MentionWatcher {
    private MentionWatcher() {}

    /** 非本账号好友的 @ 只回这段文字，不触发 AI 总结 */
    static final String NOT_FRIEND_REPLY =
            "你目前不是该账号的好友，暂不支持 @艾特总结 功能，请先添加好友后再试。";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wxlog-mention");
        t.setDaemon(true);
        return t;
    });

    /** 已处理过的插入（同名消息可能被 old / compat 两个 hook 各派发一次） */
    private static final Object RECENT_LOCK = new Object();
    private static final LinkedHashMap<String, Boolean> RECENT =
            new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 300;
                }
            };

    /** 每个群最近一次自动触发的时间，用于冷却 */
    private static final ConcurrentHashMap<String, Long> LAST_FIRED = new ConcurrentHashMap<>();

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

            EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    process(talker, content, msgSource,
                            msgIdBox == null ? 0L : msgIdBox,
                            createTimeBox == null ? 0L : createTimeBox);
                }
            });
        } catch (Throwable t) {
            ChatHook.log("mention watcher row error: " + t);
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

            Context ctx = ChatHook.appContext();
            if (ctx == null) {
                return;
            }

            boolean atMe = isAtMe(body, msgSource);
            AutoSettings cfg = AutoSettings.load(ctx);
            boolean keywordHit = containsIgnoreCase(body, cfg.keyword);
            ChatHook.log("mention check: talker=" + talker + " atMe=" + atMe
                    + " keywordHit=" + keywordHit + " enabled=" + cfg.enabled);
            if (!atMe || !keywordHit || !cfg.enabled) {
                return;
            }

            long now = System.currentTimeMillis();
            Long last = LAST_FIRED.get(talker);
            if (last != null && now - last < cfg.cooldownMin * 60_000L) {
                ChatHook.log("mention skipped (cooldown): talker=" + talker);
                return;
            }
            LAST_FIRED.put(talker, now);

            // 发送者不是本账号好友 → 直接回文本说明，不调用 AI
            if (!sender.isEmpty()) {
                Boolean friend = QueryEngine.isFriend(sender);
                ChatHook.log("mention friend check: sender=" + sender + " friend=" + friend);
                if (Boolean.FALSE.equals(friend)) {
                    ChatHook.log("mention rejected (not friend): talker=" + talker
                            + " sender=" + sender);
                    WeChatSender.sendText(talker, NOT_FRIEND_REPLY);
                    return;
                }
            }

            // 识别消息里指定的时间段；没写就用默认的「今天」
            long startMs;
            long endMs;
            TimeRangeParser.Range range = TimeRangeParser.parse(stripMentions(body), now);
            if (range != null) {
                startMs = range.startMs;
                endMs = range.endMs;
                ChatHook.log("mention time range: " + range.label);
            } else {
                long[] today = SummaryTask.todayRange();
                startMs = today[0];
                endMs = today[1];
                ChatHook.log("mention time range: default today");
            }

            ChatHook.log("mention triggered: talker=" + talker + " sender=" + sender
                    + " msgId=" + msgId);
            String askerName = sender.isEmpty() ? "" : QueryEngine.displayName(sender);
            if (askerName == null || askerName.isEmpty()) {
                askerName = sender;
            }
            WeChatSender.sendText(talker, ackText(askerName, range != null));
            ChatHook.log("mention ack text: talker=" + talker);
            AutoSummary.run(ctx, talker, startMs, endMs, msgId, askerName);
        } catch (Throwable t) {
            ChatHook.log("mention process error: " + t);
        }
    }

    /** 收到 @ 后先回一条文本告知开始总结（发完这条才开始取数、调 AI） */
    private static String ackText(String askerName, boolean hasRange) {
        String at = (askerName == null || askerName.isEmpty())
                ? "" : "@" + askerName + "\u2005";
        String what = hasRange ? "你指定的时间段" : "今天的聊天记录";
        return at + "收到，正在总结" + what + "，请稍等 1~2 分钟，完成后直接把日报发到群里。";
    }

    /** 去掉正文里的 @本人昵称 / @所有人，避免昵称里的数字干扰时间识别 */
    private static String stripMentions(String body) {
        if (body == null) {
            return "";
        }
        String s = body;
        List<String> names;
        synchronized (ID_LOCK) {
            names = new ArrayList<>(selfNames);
        }
        for (String name : names) {
            if (name != null && !name.isEmpty()) {
                s = s.replace("@" + name, " ");
            }
        }
        return s.replace("@所有人", " ");
    }

    /** 消息是否 @ 了本账号：正文里出现 @本人昵称/备注/alias/wxid，或 msgSource 里带本人 wxid */
    private static boolean isAtMe(String body, String msgSource) {
        if (!loadIdentitiesIfNeeded()) {
            return false;
        }
        String wxid;
        List<String> names;
        synchronized (ID_LOCK) {
            wxid = selfWxid;
            names = new ArrayList<>(selfNames);
        }
        for (String name : names) {
            if (name != null && !name.isEmpty() && body.contains("@" + name)) {
                return true;
            }
        }
        return wxid != null && !wxid.isEmpty() && msgSource != null && msgSource.contains(wxid);
    }

    static boolean containsIgnoreCase(String text, String keyword) {
        if (text == null || keyword == null) {
            return false;
        }
        String k = keyword.trim();
        if (k.isEmpty()) {
            return false;
        }
        return text.toLowerCase(Locale.ROOT).contains(k.toLowerCase(Locale.ROOT));
    }

    private static boolean loadIdentitiesIfNeeded() {
        synchronized (ID_LOCK) {
            long now = System.currentTimeMillis();
            if (!selfNames.isEmpty() && now - idLoadedAt < ID_TTL_MS) {
                return true;
            }
        }
        Object db = QueryEngine.messageDb();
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
        ChatHook.log("mention identity loaded: wxidPresent=" + !wxid.isEmpty()
                + " names=" + names);
        return !names.isEmpty();
    }

    private static void addName(List<String> names, String name) {
        if (name != null && !name.isEmpty() && !names.contains(name)) {
            names.add(name);
        }
    }
}
