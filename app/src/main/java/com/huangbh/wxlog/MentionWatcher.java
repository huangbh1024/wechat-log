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
 * 白名单：好友自动视为管理员，可直接使用；管理员 @本账号 发送「将@某人 设置为白名单」
 * 可以把非好友加入白名单，白名单内的非好友也能正常使用 @艾特总结（详见 Whitelist）。
 *
 * 稳定性约束：
 * - 在 insert after hook 里只做字段拷贝 + 提交任务，不做数据库查询、不发任何请求；
 * - 所有匹配、查库、AI 调用都在后台单线程执行；
 * - 只读数据库，不修改消息内容，不阻止/延迟消息落库；
 * - 非群聊、非文本、自己发的、内容不含 '@' 的消息直接丢弃。
 */
final class MentionWatcher {
    private MentionWatcher() {}

    /** 非本账号好友且不在白名单内的 @ 只回这段文字，不触发 AI 总结 */
    static final String NOT_FRIEND_REPLY =
            "你目前不是该账号的好友，且不在白名单内，暂不支持 @艾特总结 功能，"
                    + "请先添加好友或让管理员把你加入白名单后再试。";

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
            if (!atMe || !cfg.enabled) {
                return;
            }

            // 白名单管理命令优先处理（不占冷却，也不触发总结）
            if (handleWhitelistCommand(ctx, talker, sender, body, msgSource)) {
                return;
            }
            if (!keywordHit) {
                return;
            }

            // 好友自动视为管理员；非好友只有在白名单内才能用
            if (!sender.isEmpty()) {
                Boolean friend = QueryEngine.isFriend(sender);
                boolean whitelisted = Whitelist.contains(ctx, sender);
                ChatHook.log("mention access check: sender=" + sender + " friend=" + friend
                        + " whitelisted=" + whitelisted);
                if (Boolean.FALSE.equals(friend) && !whitelisted) {
                    ChatHook.log("mention rejected (not friend, not whitelisted): talker="
                            + talker + " sender=" + sender);
                    WeChatSender.sendText(talker, NOT_FRIEND_REPLY);
                    return;
                }
            }

            long now = System.currentTimeMillis();
            Long last = LAST_FIRED.get(talker);
            if (last != null && now - last < cfg.cooldownMin * 60_000L) {
                ChatHook.log("mention skipped (cooldown): talker=" + talker);
                return;
            }
            LAST_FIRED.put(talker, now);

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

    /**
     * 处理「@我 + 白名单」的管理命令。只有本账号好友（管理员）可以改白名单。
     * 返回 true 表示这条消息已当作白名单命令处理完，调用方不再走总结流程。
     */
    private static boolean handleWhitelistCommand(Context ctx, String talker, String sender,
                                                  String body, String msgSource) {
        Whitelist.Command cmd = Whitelist.parseCommand(stripMentions(body));
        if (cmd == null) {
            return false;
        }
        ChatHook.log("whitelist command parsed: add=" + cmd.add + " names=" + cmd.names
                + " sender=" + sender + " atUsers=" + parseAtUserList(msgSource));
        String senderName = displayNameOf(sender);
        if (sender.isEmpty() || !Boolean.TRUE.equals(QueryEngine.isFriend(sender))) {
            ChatHook.log("whitelist command rejected (not admin): talker=" + talker
                    + " sender=" + sender);
            WeChatSender.sendText(talker, atPrefix(senderName)
                    + "只有本账号的好友（管理员）可以设置白名单。");
            return true;
        }
        if (cmd.names.isEmpty()) {
            WeChatSender.sendText(talker, atPrefix(senderName)
                    + "请用「将@某人 设置为白名单」或「将@某人 移出白名单」的格式。");
            return true;
        }
        List<String> done = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String name : cmd.names) {
            String wxid = resolveWhitelistTarget(talker, name, msgSource, sender, cmd.names.size());
            if (wxid == null || wxid.isEmpty()) {
                failed.add(name);
                continue;
            }
            if (cmd.add) {
                boolean changed = Whitelist.add(ctx, wxid);
                ChatHook.log("whitelist add: talker=" + talker + " target=" + wxid
                        + " changed=" + changed);
            } else {
                Whitelist.remove(ctx, wxid);
                ChatHook.log("whitelist remove: talker=" + talker + " target=" + wxid);
            }
            done.add(name);
        }
        StringBuilder sb = new StringBuilder(atPrefix(senderName));
        if (!done.isEmpty()) {
            sb.append("已将");
            for (int i = 0; i < done.size(); i++) {
                if (i > 0) {
                    sb.append("、");
                }
                sb.append("@").append(done.get(i)).append("\u2005");
            }
            sb.append(cmd.add ? "加入白名单，可正常使用 @艾特总结 功能。" : "移出白名单。");
        }
        if (!failed.isEmpty()) {
            sb.append(done.isEmpty() ? "未找到联系人：" : " 未找到联系人：");
            for (int i = 0; i < failed.size(); i++) {
                if (i > 0) {
                    sb.append("、");
                }
                sb.append(failed.get(i));
            }
            sb.append("，请确认对方昵称/备注名，或直接艾特对方后再试。");
        }
        WeChatSender.sendText(talker, sb.toString());
        return true;
    }

    /** 把命令里点名的昵称解析成 wxid：优先用 msgSource 的 atuserlist，查不到再按昵称查 rcontact */
    private static String resolveWhitelistTarget(String talker, String name, String msgSource,
                                                 String sender, int targetCount) {
        if (name == null) {
            return null;
        }
        String n = name.trim();
        if (n.isEmpty()) {
            return null;
        }
        if (n.startsWith("wxid_")) {
            return n;
        }
        if (targetCount == 1) {
            // 微信群聊 @ 消息的 msgSource 里带 atuserlist（本次被艾特的 wxid 列表），
            // 去掉本账号和发送者后只剩一个时，认为就是命令里点名的那个人
            String self = currentSelfWxid();
            String only = null;
            int count = 0;
            for (String id : parseAtUserList(msgSource)) {
                if (id.equals(self) || id.equals(sender)) {
                    continue;
                }
                count++;
                only = id;
            }
            if (count == 1) {
                ChatHook.log("whitelist target resolved via atuserlist: name=" + n
                        + " wxid=" + only);
                return only;
            }
        }
        String wxid = QueryEngine.resolveUsername(n);
        if (wxid != null && !wxid.isEmpty()) {
            ChatHook.log("whitelist target resolved via rcontact: name=" + n + " wxid=" + wxid);
            return wxid;
        }
        wxid = QueryEngine.resolveGroupMemberByNickname(talker, n);
        if (wxid != null && !wxid.isEmpty()) {
            ChatHook.log("whitelist target resolved via chatroom: name=" + n + " wxid=" + wxid);
            return wxid;
        }
        ChatHook.log("whitelist target unresolved: name=" + n + " atUsers="
                + parseAtUserList(msgSource) + " self=" + currentSelfWxid()
                + " sender=" + sender);
        return null;
    }

    private static List<String> parseAtUserList(String msgSource) {
        List<String> out = new ArrayList<>();
        if (msgSource == null || msgSource.isEmpty()) {
            return out;
        }
        String open = "<atuserlist>";
        String close = "</atuserlist>";
        int a = msgSource.indexOf(open);
        int b = msgSource.indexOf(close);
        if (a < 0 || b <= a) {
            return out;
        }
        String raw = msgSource.substring(a + open.length(), b)
                .replace("<![CDATA[", "").replace("]]>", "");
        for (String part : raw.split("[,;\\s]+")) {
            String id = part.trim();
            if (!id.isEmpty() && !out.contains(id)) {
                out.add(id);
            }
        }
        return out;
    }

    private static String displayNameOf(String wxid) {
        if (wxid == null || wxid.isEmpty()) {
            return "";
        }
        String n = QueryEngine.displayName(wxid);
        return n == null || n.isEmpty() ? wxid : n;
    }

    private static String atPrefix(String name) {
        return name == null || name.isEmpty() ? "" : "@" + name + "\u2005";
    }

    private static String currentSelfWxid() {
        loadIdentitiesIfNeeded();
        synchronized (ID_LOCK) {
            return selfWxid == null ? "" : selfWxid;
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
