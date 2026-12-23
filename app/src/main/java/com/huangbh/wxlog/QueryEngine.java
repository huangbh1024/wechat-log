package com.huangbh.wxlog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 只读查询引擎，运行在微信进程内。
 *
 * 安全边界：
 * - 只执行内部拼接的 SELECT / PRAGMA，不接受请求里的任意 SQL；
 * - 所有用户输入都走参数绑定；
 * - 表名/列名只来源于 sqlite_master / PRAGMA 探测结果，并做标识符转义；
 * - 单次查询强制 LIMIT（默认 200，最大 1000），避免长时间占用数据库连接。
 */
final class QueryEngine {
    private QueryEngine() {}

    static JSONObject execute(JSONObject req) {
        try {
            return doExecute(req == null ? new JSONObject() : req);
        } catch (Throwable t) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", false);
                o.put("error", "查询失败: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    static String failJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 当前消息库连接（供 MentionWatcher 查本人身份用），找不到返回 null */
    static Object messageDb() {
        try {
            FindResult fr = findMessageDb();
            return fr.ctx == null ? null : fr.ctx.db;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按 username 查联系人备注名 / 昵称（聊天界面 Intent 里拿到的 talker）。
     * 查不到返回 null，由调用方兜底显示 username。
     */
    static String displayName(String username) {
        try {
            if (username == null || username.isEmpty()) {
                return null;
            }
            FindResult fr = findMessageDb();
            if (fr.ctx == null) {
                return null;
            }
            Object db = fr.ctx.db;
            List<String> tables = listTables(db);
            String rcontact = findTable(tables, "rcontact");
            if (rcontact == null) {
                return null;
            }
            Set<String> rawCols = columns(db, rcontact);
            Map<String, String> cm = new HashMap<>();
            for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
                for (String c : rawCols) {
                    if (c.equalsIgnoreCase(k)) {
                        cm.put(k, c);
                        break;
                    }
                }
            }
            if (!cm.containsKey("username")) {
                return null;
            }
            List<String> sel = new ArrayList<>();
            for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
                if (cm.containsKey(k)) {
                    sel.add(q(cm.get(k)));
                }
            }
            List<JSONObject> rows = selectContacts(db, rcontact, join(sel, ", "), cm,
                    q(cm.get("username")) + " = ?", new String[]{username}, 1);
            if (rows.isEmpty()) {
                return null;
            }
            JSONObject row = rows.get(0);
            String name = firstNonEmpty(row.optString("conRemark", ""),
                    row.optString("nickname", ""), row.optString("alias", ""));
            return name.isEmpty() ? null : name;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按备注名 / 昵称 / 微信号 / wxid 反查联系人 username（用于白名单命令里被 @ 的人）。
     * 按上面的顺序逐级精确匹配，只有某个字段唯一命中时才返回；查不到或命中多个返回 null。
     */
    static String resolveUsername(String name) {
        if (name == null) {
            return null;
        }
        String target = name.trim();
        if (target.isEmpty()) {
            return null;
        }
        try {
            FindResult fr = findMessageDb();
            if (fr.ctx == null) {
                return null;
            }
            Object db = fr.ctx.db;
            List<String> tables = listTables(db);
            String rcontact = findTable(tables, "rcontact");
            if (rcontact == null) {
                return null;
            }
            Set<String> rawCols = columns(db, rcontact);
            Map<String, String> cm = new HashMap<>();
            for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
                for (String c : rawCols) {
                    if (c.equalsIgnoreCase(k)) {
                        cm.put(k, c);
                        break;
                    }
                }
            }
            String uCol = cm.get("username");
            if (uCol == null) {
                return null;
            }
            for (String k : new String[]{"conRemark", "nickname", "alias", "username"}) {
                String f = cm.get(k);
                if (f == null) {
                    continue;
                }
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                String sql = "SELECT " + q(uCol) + " AS u FROM " + q(rcontact)
                        + " WHERE " + q(f) + " = ? LIMIT 20";
                try (RefCursor c = RefCursor.query(db, sql, new String[]{target})) {
                    while (c.moveToNext()) {
                        String u = c.getString("u");
                        if (u != null && !u.isEmpty()) {
                            ids.add(u);
                        }
                    }
                }
                if (ids.size() == 1) {
                    return ids.iterator().next();
                }
                if (ids.size() > 1) {
                    ChatHook.log("resolveUsername ambiguous: field=" + k + " count=" + ids.size());
                    return null;
                }
            }
            return null;
        } catch (Throwable t) {
            ChatHook.log("resolveUsername failed: " + t);
            return null;
        }
    }

    /**
     * 按「群昵称」反查群成员 wxid。微信 @ 插入的是群昵称（群名片），不一定等于 rcontact
     * 里的备注/昵称，所以要从 chatroom 表里找：优先解析 RoomData（protobuf：
     * 成员列表里 wxID 在字段 1、displayName/群昵称 在字段 2），再兜底尝试文本成员列表列。
     *
     * 返回 null 表示没找到或无法解析。
     */
    static String resolveGroupMemberByNickname(String talker, String name) {
        if (talker == null || talker.isEmpty() || name == null) {
            return null;
        }
        String target = name.trim();
        if (target.isEmpty()) {
            return null;
        }
        try {
            FindResult fr = findMessageDb();
            if (fr.ctx == null) {
                return null;
            }
            Object db = fr.ctx.db;
            List<String> tables = listTables(db);
            String chatroom = findTable(tables, "chatroom");
            if (chatroom == null) {
                ChatHook.log("group nickname resolve: chatroom table not found");
                return null;
            }
            Set<String> rawCols = columns(db, chatroom);
            String keyCol = null;
            for (String c : rawCols) {
                if (c.equalsIgnoreCase("chatroomname") || c.equalsIgnoreCase("username")
                        || c.equalsIgnoreCase("chatroom")) {
                    keyCol = c;
                    break;
                }
            }
            if (keyCol == null) {
                ChatHook.log("group nickname resolve: no key column in chatroom, cols=" + rawCols);
                return null;
            }
            String sql = "SELECT * FROM " + q(chatroom) + " WHERE " + q(keyCol) + " = ? LIMIT 1";
            try (RefCursor c = RefCursor.query(db, sql, new String[]{talker})) {
                if (!c.moveToNext()) {
                    ChatHook.log("group nickname resolve: no chatroom row for talker");
                    return null;
                }
                String[] colNames = c.getColumnNames();
                // 1) RoomData protobuf
                for (String cn : colNames) {
                    if (cn == null) {
                        continue;
                    }
                    String low = cn.toLowerCase(Locale.ROOT);
                    if (low.contains("roomdata") || low.contains("room_data")) {
                        byte[] blob = c.getBlob(cn);
                        if (blob != null && blob.length > 0) {
                            String wxid = findMemberInRoomData(blob, target);
                            ChatHook.log("group nickname resolve: roomdata col=" + cn
                                    + " bytes=" + blob.length + " hit=" + (wxid != null));
                            if (wxid != null && !wxid.isEmpty()) {
                                return wxid;
                            }
                        }
                    }
                }
                // 2) 兜底：文本形式的成员 wxid 列表 + 群昵称列表
                String userIds = null;
                String userNames = null;
                for (String cn : colNames) {
                    if (cn == null) {
                        continue;
                    }
                    String low = cn.toLowerCase(Locale.ROOT);
                    if (low.contains("usernamelist") || low.contains("username_list")
                            || low.contains("memberlist") || low.contains("member_list")) {
                        userIds = cn;
                    } else if (low.contains("displaynamelist") || low.contains("display_name_list")
                            || low.contains("memberdisplayname") || low.contains("member_displayname")) {
                        userNames = cn;
                    }
                }
                if (userIds != null && userNames != null) {
                    String wxid = matchPairedLists(c.getString(userIds), c.getString(userNames), target);
                    ChatHook.log("group nickname resolve: text list cols=" + userIds + "/" + userNames
                            + " hit=" + (wxid != null));
                    if (wxid != null && !wxid.isEmpty()) {
                        return wxid;
                    }
                } else {
                    ChatHook.log("group nickname resolve: no roomdata/text-list cols, cols="
                            + java.util.Arrays.toString(colNames));
                }
            }
        } catch (Throwable t) {
            ChatHook.log("group nickname resolve failed: " + t);
        }
        return null;
    }

    /** 在 RoomData(protobuf) 里找 displayName == target 的成员 wxid */
    private static String findMemberInRoomData(byte[] data, String target) {
        if (data == null || data.length == 0) {
            return null;
        }
        int pos = 0;
        while (pos < data.length) {
            long[] key = readVarint(data, pos, data.length);
            if (key == null) {
                return null;
            }
            int field = (int) (key[0] >>> 3);
            int wire = (int) (key[0] & 7);
            pos = (int) key[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos, data.length);
                if (len == null) {
                    return null;
                }
                int start = (int) len[1];
                int size = (int) len[0];
                int end = start + size;
                if (size < 0 || end < start || end > data.length) {
                    return null;
                }
                String wxid = matchMemberMessage(data, start, end, target);
                if (wxid != null) {
                    return wxid;
                }
                pos = end;
            } else if (wire == 0) {
                long[] v = readVarint(data, pos, data.length);
                if (v == null) {
                    return null;
                }
                pos = (int) v[1];
            } else if (wire == 1) {
                pos += 8;
            } else if (wire == 5) {
                pos += 4;
            } else {
                return null;
            }
        }
        return null;
    }

    /** 解析一个成员子消息：字段 1=wxid，字段 2=群昵称(displayName) */
    private static String matchMemberMessage(byte[] data, int start, int end, String target) {
        int pos = start;
        String wxid = null;
        String display = null;
        List<String> strings = new ArrayList<>();
        while (pos < end) {
            long[] key = readVarint(data, pos, end);
            if (key == null) {
                break;
            }
            int field = (int) (key[0] >>> 3);
            int wire = (int) (key[0] & 7);
            pos = (int) key[1];
            if (wire == 2) {
                long[] len = readVarint(data, pos, end);
                if (len == null) {
                    break;
                }
                int s = (int) len[1];
                int size = (int) len[0];
                int e = s + size;
                if (size < 0 || e < s || e > end) {
                    break;
                }
                String str = new String(data, s, size, StandardCharsets.UTF_8);
                strings.add(str);
                if (field == 1) {
                    wxid = str;
                } else if (field == 2) {
                    display = str;
                }
                pos = e;
            } else if (wire == 0) {
                long[] v = readVarint(data, pos, end);
                if (v == null) {
                    break;
                }
                pos = (int) v[1];
            } else if (wire == 1) {
                pos += 8;
            } else if (wire == 5) {
                pos += 4;
            } else {
                break;
            }
        }
        if (wxid != null && !wxid.isEmpty() && target.equals(display)) {
            return wxid;
        }
        // 字段编号不一致时的宽松兜底：某个字符串正好是群昵称，另一个像 username 的字符串就当 wxid
        if (strings.contains(target)) {
            for (String s : strings) {
                if (!s.equals(target) && looksLikeUsername(s)) {
                    return s;
                }
            }
        }
        return null;
    }

    private static boolean looksLikeUsername(String s) {
        if (s == null || s.isEmpty() || s.length() > 128) {
            return false;
        }
        if (s.startsWith("wxid_") || s.contains("@chatroom")) {
            return true;
        }
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.')) {
                return false;
            }
        }
        return true;
    }

    private static String matchPairedLists(String ids, String names, String target) {
        if (ids == null || names == null || ids.isEmpty() || names.isEmpty()) {
            return null;
        }
        String[][] pairs = new String[][]{
                {";", ";"}, {",", ","}, {"\u0001", "\u0001"}, {"\u0005", "\u0005"}, {"\n", "\n"},
                {";", "、"}, {",", "、"}, {"\u0001", "、"}, {"\u0005", "、"}, {"\n", "、"}
        };
        for (String[] pair : pairs) {
            String[] idArr = ids.split(Pattern.quote(pair[0]), -1);
            String[] nmArr = names.split(Pattern.quote(pair[1]), -1);
            if (idArr.length != nmArr.length || idArr.length <= 1) {
                continue;
            }
            for (int i = 0; i < nmArr.length; i++) {
                if (target.equals(nmArr[i].trim()) && !idArr[i].trim().isEmpty()) {
                    return idArr[i].trim();
                }
            }
        }
        return null;
    }

    private static long[] readVarint(byte[] data, int pos, int limit) {
        long result = 0;
        int shift = 0;
        int i = pos;
        while (i < limit && shift < 64) {
            int b = data[i++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new long[]{result, i};
            }
            shift += 7;
        }
        return null;
    }

    /**
     * 判断 username 是否为本账号好友：查 rcontact 的 type 标志位。
     * rcontact.type 低位的常见取值（微信长期沿用）：1/3/7 及带 256/2048/8192/65536 等
     * 附加位的仍算好友；4 是同群非好友；8~11 是已删除或被删除；33 是公众号。
     * 这里只认「有好友标志位、且没有删除标志位、不是公众号」，其余一律当作非好友。
     *
     * 返回 null 表示当前无法判断（没拿到数据库 / rcontact / type 字段），调用方自行决定。
     */
    static Boolean isFriend(String username) {
        if (username == null || username.isEmpty()) {
            return null;
        }
        try {
            FindResult fr = findMessageDb();
            if (fr.ctx == null) {
                return null;
            }
            Object db = fr.ctx.db;
            List<String> tables = listTables(db);
            String rcontact = findTable(tables, "rcontact");
            if (rcontact == null) {
                return null;
            }
            Set<String> rawCols = columns(db, rcontact);
            String uCol = null;
            String tCol = null;
            String vCol = null;
            for (String c : rawCols) {
                if (c.equalsIgnoreCase("username")) {
                    uCol = c;
                } else if (c.equalsIgnoreCase("type")) {
                    tCol = c;
                } else if (c.equalsIgnoreCase("verifyFlag")) {
                    vCol = c;
                }
            }
            if (uCol == null) {
                return null;
            }
            String sql = "SELECT " + (tCol == null ? "0" : q(tCol)) + " AS ct"
                    + (vCol == null ? "" : ", " + q(vCol) + " AS vf")
                    + " FROM " + q(rcontact) + " WHERE " + q(uCol) + " = ? LIMIT 1";
            try (RefCursor c = RefCursor.query(db, sql, new String[]{username})) {
                if (!c.moveToNext()) {
                    return Boolean.FALSE;
                }
                if (tCol == null) {
                    return null;
                }
                long type = c.getLong("ct");
                long verifyFlag = vCol == null ? 0L : c.getLong("vf");
                boolean friend = (type & 1L) != 0L
                        && (type & 8L) == 0L
                        && verifyFlag == 0L
                        && !username.startsWith("gh_");
                ChatHook.log("friend check raw: type=" + type + " verifyFlag=" + verifyFlag
                        + " friend=" + friend);
                return friend;
            }
        } catch (Throwable t) {
            ChatHook.log("friend check failed: " + t);
            return null;
        }
    }

    private static JSONObject doExecute(JSONObject req) throws Exception {
        String target = req.optString("target", "").trim();
        String directTalker = req.optString("talker", "").trim();
        if (target.isEmpty() && directTalker.isEmpty()) {
            return errorJson("target 不能为空（联系人备注/昵称/微信号/群名称，或直接传 talker）");
        }

        int limit = req.optInt("limit", Config.DEFAULT_LIMIT);
        if (limit <= 0) {
            limit = Config.DEFAULT_LIMIT;
        }
        if (limit > Config.MAX_LIMIT) {
            limit = Config.MAX_LIMIT;
        }
        int offset = Math.max(0, req.optInt("offset", 0));
        boolean includeRaw = req.optBoolean("includeRaw", false);

        Long startMs = optEpochMs(req, "start");
        Long endMs = optEpochMs(req, "end");
        if (startMs != null && endMs != null && startMs > endMs) {
            return errorJson("start 不能晚于 end");
        }
        boolean latest = (startMs == null && endMs == null);

        FindResult fr = findMessageDb();
        DbCtx ctx = fr.ctx;
        if (ctx == null) {
            JSONObject resp = new JSONObject();
            resp.put("ok", false);
            resp.put("error", "未找到已打开的微信消息数据库（详细诊断见 debug 字段）。");
            resp.put("debug", fr.debug);
            return resp;
        }

        List<String> tables = listTables(ctx.db);
        JSONObject talker;
        if (!directTalker.isEmpty()) {
            talker = contactJson(directTalker, directTalker);
        } else {
            talker = resolveContact(ctx.db, target, tables);
        }
        if (talker.has("error")) {
            JSONObject resp = new JSONObject();
            resp.put("ok", false);
            resp.put("error", talker.optString("error"));
            if (talker.has("candidates")) {
                resp.put("candidates", talker.optJSONArray("candidates"));
            }
            return resp;
        }

        String talkerId = talker.optString("username", "");
        boolean isGroup = talkerId.endsWith("@chatroom");

        // 参数绑定 + 强 LIMIT
        List<String> args = new ArrayList<>();
        StringBuilder where = new StringBuilder();
        where.append(q(ctx.c("talker"))).append(" = ?");
        args.add(talkerId);
        if (!latest) {
            if (startMs != null) {
                where.append(" AND ").append(q(ctx.c("createTime"))).append(" >= ?");
                args.add(String.valueOf(ctx.ctInMs ? startMs : startMs / 1000L));
            }
            if (endMs != null) {
                where.append(" AND ").append(q(ctx.c("createTime"))).append(" <= ?");
                args.add(String.valueOf(ctx.ctInMs ? endMs : endMs / 1000L));
            }
        }

        String orderAsc = " ORDER BY " + q(ctx.c("createTime")) + " ASC"
                + (ctx.c("msgId") != null ? ", " + q(ctx.c("msgId")) + " ASC" : "");
        String orderDesc = " ORDER BY " + q(ctx.c("createTime")) + " DESC"
                + (ctx.c("msgId") != null ? ", " + q(ctx.c("msgId")) + " DESC" : "");

        String sql;
        if (latest) {
            sql = "SELECT " + ctx.selectList + " FROM " + q(ctx.table) + " WHERE " + where
                    + orderDesc + " LIMIT ? OFFSET ?";
        } else {
            sql = "SELECT " + ctx.selectList + " FROM " + q(ctx.table) + " WHERE " + where
                    + orderAsc + " LIMIT ? OFFSET ?";
        }
        args.add(String.valueOf(limit));
        args.add(String.valueOf(offset));

        List<Row> rows = new ArrayList<>();
        try (RefCursor c = RefCursor.query(ctx.db, sql, args.toArray(new String[0]))) {
            while (c.moveToNext()) {
                Row r = new Row();
                if (ctx.c("msgId") != null) {
                    r.msgId = c.getLong("msgId");
                }
                if (ctx.c("msgSvrId") != null) {
                    r.msgSvrId = c.getLong("msgSvrId");
                }
                r.type = c.getInt("type");
                r.isSend = c.getInt("isSend");
                r.createTime = c.getLong("createTime");
                if (r.createTime > 0 && r.createTime < 100000000000L) {
                    // 老版本 createTime 是秒，8.x 是毫秒；统一成毫秒
                    r.createTime *= 1000L;
                }
                r.content = c.getString("content");
                if (ctx.c("imgPath") != null) {
                    r.imgPath = c.getString("imgPath");
                }
                rows.add(r);
            }
        }
        if (latest) {
            Collections.reverse(rows);
        }

        // 群聊需要把发送者 wxid 解析成昵称/备注；在游标关闭后按需查询并缓存
        NameLookup names = new NameLookup(ctx.db, tables);
        String talkerName = talker.optString("name", talkerId);
        JSONArray messages = new JSONArray();
        for (Row r : rows) {
            messages.put(toMessageJson(r, ctx, isGroup, talkerId, talkerName, names, includeRaw));
        }

        JSONObject query = new JSONObject();
        query.put("target", target);
        query.put("latest", latest);
        query.put("limit", limit);
        query.put("offset", offset);
        if (startMs != null) {
            query.put("startMs", startMs);
        }
        if (endMs != null) {
            query.put("endMs", endMs);
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("db", ctx.path);
        resp.put("talker", talker);
        resp.put("query", query);
        resp.put("count", messages.length());
        resp.put("messages", messages);
        return resp;
    }

    // ---------------------------------------------------------------------
    // 数据库 / 表探测
    // ---------------------------------------------------------------------

    private static final class DbCtx {
        final Object db;
        final String path;
        final String table;
        final Map<String, String> col;
        final String selectList;
        final boolean ctInMs;

        DbCtx(Object db, String path, String table, Map<String, String> col, long maxCreateTime) {
            this.db = db;
            this.path = path;
            this.table = table;
            this.col = col;
            this.ctInMs = maxCreateTime > 100000000000L;
            StringBuilder sb = new StringBuilder();
            for (String k : new String[]{"msgId", "msgSvrId", "type", "isSend", "createTime", "talker", "content", "imgPath"}) {
                String actual = col.get(k);
                if (actual == null) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(q(actual)).append(" AS ").append(q(k));
            }
            this.selectList = sb.toString();
        }

        String c(String key) {
            return col.get(key);
        }
    }

    private static final class FindResult {
        final DbCtx ctx;
        final JSONObject debug;

        FindResult(DbCtx ctx, JSONObject debug) {
            this.ctx = ctx;
            this.debug = debug;
        }
    }

    private static FindResult findMessageDb() {
        List<Map.Entry<String, Object>> all = DbRegistry.snapshot();
        List<Map.Entry<String, Object>> preferred = new ArrayList<>();
        List<Map.Entry<String, Object>> others = new ArrayList<>();
        for (Map.Entry<String, Object> e : all) {
            String p = e.getKey().toLowerCase(Locale.ROOT);
            if (looksLikeMessageDb(p)) {
                preferred.add(e);
            } else {
                others.add(e);
            }
        }
        List<Map.Entry<String, Object>> order = new ArrayList<>(preferred);
        order.addAll(others);

        JSONObject debug = new JSONObject();
        JSONArray dbDebug = new JSONArray();
        try {
            debug.put("wcdbClassFound", WcdbHook.isWcdbClassFound());
            debug.put("wcdbCoreClassFound", WcdbHook.isWcdbCoreClassFound());
            debug.put("openHooked", WcdbHook.getOpenHookedCount());
            debug.put("coreHooked", WcdbHook.getCoreHookedCount());
            debug.put("compatHooked", WcdbHook.getCompatHookedCount());
            debug.put("stdOpenHooked", WcdbHook.getStdOpenHookedCount());
            debug.put("oldOpenFired", WcdbHook.getOldOpenFired());
            debug.put("oldInsertFired", WcdbHook.getOldInsertFired());
            debug.put("oldCallFired", WcdbHook.getOldCallFired());
            debug.put("coreCtorFired", WcdbHook.getCoreCtorFired());
            debug.put("coreGetHandleFired", WcdbHook.getCoreGetHandleFired());
            debug.put("compatCtorFired", WcdbHook.getCompatCtorFired());
            debug.put("compatWrapFired", WcdbHook.getCompatWrapFired());
            debug.put("compatCallFired", WcdbHook.getCompatCallFired());
            debug.put("compatInsertFired", WcdbHook.getCompatInsertFired());
            debug.put("appOnCreateFired", WcdbHook.getAppOnCreateFired());
            debug.put("launcherCreateFired", WcdbHook.getLauncherCreateFired());
            debug.put("handleCallFired", WcdbHook.getHandleCallFired());
            debug.put("ormCallFired", WcdbHook.getOrmCallFired());
            debug.put("loaderNames", WcdbHook.getLoaderNames());
            debug.put("insertHooked", WcdbHook.isInsertHooked());
            debug.put("lastHookError", WcdbHook.getLastError());
            debug.put("dbCount", all.size());
        } catch (Throwable ignored) {
        }

        DbCtx best = null;
        long bestMax = Long.MIN_VALUE;
        for (Map.Entry<String, Object> e : order) {
            Object db = e.getValue();
            String path = e.getKey();
            JSONObject d = new JSONObject();
            try {
                d.put("path", path);
                List<String> tables = listTables(db);
                d.put("tableCount", tables.size());
                JSONArray sample = new JSONArray();
                for (int i = 0; i < tables.size() && i < 12; i++) {
                    sample.put(tables.get(i));
                }
                d.put("tables", sample);
                String table = findMessageTable(db, tables);
                if (table == null) {
                    d.put("messageTable", JSONObject.NULL);
                    dbDebug.put(d);
                    continue;
                }
                d.put("messageTable", table);
                Map<String, String> cm = resolveCols(columns(db, table));
                d.put("columns", new JSONArray(cm.values()));
                if (!hasRequiredCols(cm)) {
                    d.put("reason", "missing required columns");
                    dbDebug.put(d);
                    continue;
                }
                long max = maxCreateTime(db, table, cm.get("createTime"));
                d.put("maxCreateTime", max);
                if (best == null || max > bestMax) {
                    best = new DbCtx(db, path, table, cm, max);
                    bestMax = max;
                }
            } catch (Throwable t) {
                try {
                    d.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                }
                // 数据库可能已关闭（如切换账号），移除引用，下次 open 时会重新捕获
                DbRegistry.drop(path, db);
            }
            dbDebug.put(d);
        }
        try {
            debug.put("dbs", dbDebug);
        } catch (Throwable ignored) {
        }
        return new FindResult(best, debug);
    }

    private static boolean looksLikeMessageDb(String lowerPath) {
        return lowerPath.contains("enmicromsg")
                || lowerPath.contains("/message/")
                || lowerPath.contains("message_")
                || lowerPath.endsWith("message.db")
                || lowerPath.contains("/msg/");
    }

    private static String findMessageTable(Object db, List<String> tables) throws Exception {
        String fallback = null;
        String named = null;
        // 第一轮：按常见表名找
        for (String t : tables) {
            String l = t.toLowerCase(Locale.ROOT);
            if (l.contains("fts")) {
                continue;
            }
            boolean candidate = l.equals("message") || l.equals("msg")
                    || l.startsWith("message_") || l.startsWith("msg_");
            if (!candidate) {
                continue;
            }
            if (!hasRequiredCols(resolveCols(columns(db, t)))) {
                continue;
            }
            if (l.equals("message")) {
                return t;
            }
            if (fallback == null) {
                fallback = t;
            }
        }
        if (fallback != null) {
            return fallback;
        }
        // 第二轮：表名变了也按列集合扫描所有普通表（排除 sqlite_/fts/系统表）
        for (String t : tables) {
            String l = t.toLowerCase(Locale.ROOT);
            if (l.startsWith("sqlite_") || l.contains("fts") || l.equals("android_metadata")) {
                continue;
            }
            try {
                if (hasRequiredCols(resolveCols(columns(db, t)))) {
                    named = t;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        return named;
    }

    private static List<String> listTables(Object db) throws Exception {
        List<String> out = new ArrayList<>();
        try (RefCursor c = RefCursor.query(db,
                "SELECT name FROM sqlite_master WHERE type='table'", null)) {
            while (c.moveToNext()) {
                String n = c.getString("name");
                if (n != null) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    private static Set<String> columns(Object db, String table) throws Exception {
        Set<String> out = new HashSet<>();
        try (RefCursor c = RefCursor.query(db, "PRAGMA table_info(" + q(table) + ")", null)) {
            while (c.moveToNext()) {
                String n = c.getString("name");
                if (n != null) {
                    out.add(n);
                }
            }
        }
        if (out.isEmpty()) {
            // 某些 WCDB/SQLite 实现对 PRAGMA rawQuery 支持不好，退回 SELECT * LIMIT 0 取列名
            try (RefCursor c = RefCursor.query(db, "SELECT * FROM " + q(table) + " LIMIT 0", null)) {
                for (String n : c.getColumnNames()) {
                    if (n != null) {
                        out.add(n);
                    }
                }
            }
        }
        return out;
    }

    private static Map<String, String> resolveCols(Set<String> cols) {
        Map<String, String> m = new HashMap<>();
        for (String k : new String[]{"msgId", "msgSvrId", "type", "isSend", "createTime", "talker", "content", "imgPath"}) {
            for (String c : cols) {
                if (c.equalsIgnoreCase(k)) {
                    m.put(k, c);
                    break;
                }
            }
        }
        return m;
    }

    private static boolean hasRequiredCols(Map<String, String> cm) {
        return cm.containsKey("talker") && cm.containsKey("createTime")
                && cm.containsKey("content") && cm.containsKey("type")
                && cm.containsKey("isSend");
    }

    private static long maxCreateTime(Object db, String table, String createTimeCol) throws Exception {
        try (RefCursor c = RefCursor.query(db,
                "SELECT MAX(" + q(createTimeCol) + ") AS mx FROM " + q(table), null)) {
            if (c.moveToNext()) {
                return c.getLong("mx");
            }
        }
        return 0L;
    }

    private static String findTable(List<String> tables, String want) {
        for (String t : tables) {
            if (t.equalsIgnoreCase(want)) {
                return t;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // 联系人解析
    // ---------------------------------------------------------------------

    private static JSONObject resolveContact(Object db, String target, List<String> tables) throws Exception {
        boolean looksLikeId = target.startsWith("wxid_")
                || target.endsWith("@chatroom")
                || "filehelper".equals(target);

        String rcontact = findTable(tables, "rcontact");
        if (rcontact == null) {
            if (looksLikeId) {
                return contactJson(target, target);
            }
            return errorJson("未找到联系人表 rcontact，无法按名称解析: " + target);
        }

        Set<String> rawCols = columns(db, rcontact);
        Map<String, String> cm = new HashMap<>();
        for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
            for (String c : rawCols) {
                if (c.equalsIgnoreCase(k)) {
                    cm.put(k, c);
                    break;
                }
            }
        }
        if (!cm.containsKey("username")) {
            if (looksLikeId) {
                return contactJson(target, target);
            }
            return errorJson("rcontact 表缺少 username 字段");
        }

        List<String> sel = new ArrayList<>();
        for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
            if (cm.containsKey(k)) {
                sel.add(q(cm.get(k)));
            }
        }
        String selectList = join(sel, ", ");

        // 1) 精确匹配：username > alias > conRemark > nickname
        Map<String, JSONObject> found = new LinkedHashMap<>();
        Map<String, Integer> ranks = new HashMap<>();
        int rank = 0;
        for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
            String f = cm.get(k);
            if (f != null) {
                List<JSONObject> rows = selectContacts(db, rcontact, selectList, cm,
                        q(f) + " = ?", new String[]{target}, 20);
                for (JSONObject row : rows) {
                    String u = row.optString("username", "");
                    if (u.isEmpty()) {
                        continue;
                    }
                    Integer old = ranks.get(u);
                    if (old == null || rank < old) {
                        ranks.put(u, rank);
                        found.put(u, row);
                    }
                }
            }
            rank++;
        }

        if (!found.isEmpty()) {
            int min = Integer.MAX_VALUE;
            for (int r : ranks.values()) {
                min = Math.min(min, r);
            }
            List<JSONObject> best = new ArrayList<>();
            for (Map.Entry<String, JSONObject> e : found.entrySet()) {
                if (ranks.get(e.getKey()) != null && ranks.get(e.getKey()) == min) {
                    best.add(e.getValue());
                }
            }
            if (best.size() == 1) {
                return toContact(best.get(0));
            }
            return ambiguous("匹配到多个联系人，请使用更精确的备注名/昵称/微信号", best);
        }

        if (looksLikeId) {
            return contactJson(target, target);
        }

        // 2) 模糊匹配（备注/昵称/微信号）
        List<String> ors = new ArrayList<>();
        List<String> likeArgs = new ArrayList<>();
        String escaped = "%" + escapeLike(target) + "%";
        for (String k : new String[]{"conRemark", "nickname", "alias"}) {
            if (cm.containsKey(k)) {
                ors.add(q(cm.get(k)) + " LIKE ? ESCAPE '\\'");
                likeArgs.add(escaped);
            }
        }
        if (ors.isEmpty()) {
            return errorJson("未找到联系人: " + target);
        }
        List<JSONObject> fuzzy = selectContacts(db, rcontact, selectList, cm,
                "(" + join(ors, " OR ") + ")", likeArgs.toArray(new String[0]), 20);
        Map<String, JSONObject> uniq = new LinkedHashMap<>();
        for (JSONObject row : fuzzy) {
            String u = row.optString("username", "");
            if (!u.isEmpty() && !uniq.containsKey(u)) {
                uniq.put(u, row);
            }
        }
        if (uniq.size() == 1) {
            return toContact(uniq.values().iterator().next());
        }
        if (uniq.isEmpty()) {
            return errorJson("未找到联系人: " + target);
        }
        return ambiguous("匹配到多个联系人，请使用更精确的备注名/昵称/微信号",
                new ArrayList<>(uniq.values()));
    }

    private static List<JSONObject> selectContacts(Object db, String table, String selectList,
                                                   Map<String, String> cm, String where,
                                                   String[] args, int limit) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        String sql = "SELECT " + selectList + " FROM " + q(table) + " WHERE " + where
                + " LIMIT " + limit;
        try (RefCursor c = RefCursor.query(db, sql, args)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                for (Map.Entry<String, String> e : cm.entrySet()) {
                    String v = c.getString(e.getValue());
                    if (v != null && !v.isEmpty()) {
                        o.put(e.getKey(), v);
                    }
                }
                out.add(o);
            }
        }
        return out;
    }

    private static JSONObject toContact(JSONObject row) {
        String username = row.optString("username", "");
        String name = firstNonEmpty(row.optString("conRemark", ""),
                row.optString("nickname", ""), row.optString("alias", ""), username);
        return contactJson(username, name);
    }

    private static JSONObject contactJson(String username, String name) {
        JSONObject o = new JSONObject();
        try {
            o.put("username", username);
            o.put("name", name == null || name.isEmpty() ? username : name);
            o.put("isGroup", username.endsWith("@chatroom"));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONObject ambiguous(String msg, List<JSONObject> rows) {
        JSONObject o = errorJson(msg);
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject r : rows) {
                arr.put(toContact(r));
            }
            o.put("candidates", arr);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONObject errorJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("error", msg);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    // ---------------------------------------------------------------------
    // 消息行 -> JSON
    // ---------------------------------------------------------------------

    private static final class Row {
        long msgId;
        long msgSvrId;
        int type;
        int isSend;
        long createTime;
        String content;
        String imgPath;
    }

    private static JSONObject toMessageJson(Row r, DbCtx ctx, boolean isGroup,
                                            String talkerId, String talkerName,
                                            NameLookup names, boolean includeRaw) throws Exception {
        String raw = r.content;
        String text = raw == null ? "" : raw;

        String senderId;
        if (r.isSend == 1) {
            senderId = "self";
        } else if (isGroup) {
            // 群消息 content 前缀为 "<发送者wxid>:\n正文"
            int idx = text.indexOf(":\n");
            if (r.type != 10000 && idx > 0 && idx <= 64) {
                senderId = text.substring(0, idx);
                text = text.substring(idx + 2);
            } else {
                senderId = null;
            }
        } else {
            senderId = talkerId;
        }

        String senderName;
        if (r.isSend == 1) {
            senderName = "我";
        } else if (senderId == null) {
            senderName = "";
        } else if (isGroup) {
            senderName = names.name(senderId);
        } else {
            senderName = talkerName;
        }

        JSONObject m = new JSONObject();
        if (ctx.c("msgId") != null) {
            m.put("msgId", r.msgId);
        }
        if (ctx.c("msgSvrId") != null) {
            m.put("msgSvrId", r.msgSvrId);
        }
        m.put("ts", r.createTime);
        m.put("time", MessageParser.formatTime(r.createTime));
        m.put("type", r.type);
        m.put("typeName", MessageParser.typeName(r.type));
        m.put("isSend", r.isSend == 1 ? 1 : 0);
        m.put("sender", senderId == null ? JSONObject.NULL : senderId);
        m.put("senderName", senderName);
        m.put("content", MessageParser.render(r.type, text));
        if (includeRaw) {
            m.put("raw", MessageParser.truncate(raw == null ? "" : raw, 4000));
        }
        return m;
    }

    private static final class NameLookup {
        private final Object db;
        private final String table;
        private final String selectList;
        private final Map<String, String> cm;
        private final Map<String, String> cache = new HashMap<>();

        NameLookup(Object db, List<String> tables) {
            this.db = db;
            String t = findTable(tables, "rcontact");
            Map<String, String> m = new HashMap<>();
            String sl = "";
            if (t != null) {
                try {
                    Set<String> rawCols = columns(db, t);
                    List<String> sel = new ArrayList<>();
                    for (String k : new String[]{"username", "alias", "conRemark", "nickname"}) {
                        for (String c : rawCols) {
                            if (c.equalsIgnoreCase(k)) {
                                m.put(k, c);
                                sel.add(q(c));
                                break;
                            }
                        }
                    }
                    sl = join(sel, ", ");
                } catch (Throwable ignored) {
                    m.clear();
                }
            }
            this.table = t;
            this.cm = m;
            this.selectList = sl;
        }

        String name(String wxid) {
            if (wxid == null || wxid.isEmpty()) {
                return "";
            }
            String cached = cache.get(wxid);
            if (cached != null) {
                return cached;
            }
            String n = wxid;
            try {
                if (table != null && cm.containsKey("username") && !selectList.isEmpty()) {
                    List<JSONObject> rows = selectContacts(db, table, selectList, cm,
                            q(cm.get("username")) + " = ?", new String[]{wxid}, 1);
                    if (!rows.isEmpty()) {
                        JSONObject row = rows.get(0);
                        n = firstNonEmpty(row.optString("conRemark", ""),
                                row.optString("nickname", ""),
                                row.optString("alias", ""), wxid);
                    }
                }
            } catch (Throwable ignored) {
            }
            cache.put(wxid, n);
            return n;
        }
    }

    // ---------------------------------------------------------------------
    // 工具方法
    // ---------------------------------------------------------------------

    private static Long optEpochMs(JSONObject o, String key) {
        if (!o.has(key) || o.isNull(key)) {
            return null;
        }
        Object v = o.opt(key);
        long n;
        if (v instanceof Number) {
            n = ((Number) v).longValue();
        } else {
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) {
                return null;
            }
            try {
                n = Long.parseLong(s);
            } catch (Throwable t) {
                return null;
            }
        }
        if (n <= 0) {
            return null;
        }
        // 兼容秒级时间戳
        if (n < 100_000_000_000L) {
            n *= 1000L;
        }
        return n;
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            if (sb.length() > 0) {
                sb.append(sep);
            }
            sb.append(s);
        }
        return sb.toString();
    }

    private static String q(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }
}
