package com.huangbh.wxlog;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 记录本模块发出去的「群聊日报」图片在 message 表里对应的消息 id，
 * 总结时据此把这些自己发送的总结图片从聊天记录里过滤掉。
 *
 * 记录方式：WeChatSender 拉起 SendImgProxyUI 之前 markSending(talker)，
 * WcdbHook 观察到 message 表插入之后调 onMessageRow(cv)，命中则写进 SharedPreferences。
 * 另有一个兜底：历史遗留（本次改动之前发出的）图片按「WxLog 生成图片的时间戳」
 * 与消息时间相近来识别。
 */
final class SummaryImageStore {
    private static final String PREF_KEY = "summary_image_ids";
    private static final long PENDING_TTL_MS = 2 * 60 * 1000L;
    private static final long LEGACY_WINDOW_BEFORE_MS = 2_000L;
    private static final long LEGACY_WINDOW_AFTER_MS = 60_000L;
    private static final long LEGACY_CACHE_MS = 60_000L;

    private static volatile String pendingTalker = "";
    private static volatile long pendingSince = 0L;

    private static volatile long legacyLoadedAt = 0L;
    private static volatile List<Long> legacyTimes = new ArrayList<>();

    private SummaryImageStore() {}

    /** 即将把一张总结图片发到 talker（在拉起 SendImgProxyUI 之前调用） */
    static void markSending(String talker) {
        if (talker == null || talker.isEmpty()) {
            return;
        }
        pendingTalker = talker;
        pendingSince = System.currentTimeMillis();
    }

    /** WcdbHook 观察到 message 表插入（在微信自己的数据库线程里调用，只做轻量判断） */
    static void onMessageRow(ContentValues cv) {
        try {
            if (cv == null) {
                return;
            }
            String talker = cv.getAsString("talker");
            if (talker == null || !talker.equals(pendingTalker)) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - pendingSince > PENDING_TTL_MS) {
                pendingTalker = "";
                return;
            }
            if (intOf(cv.get("isSend")) != 1) {
                return;
            }
            int type = intOf(cv.get("type"));
            if ((type & 0xFFFF) != 3) {
                return;
            }
            Context ctx = ChatHook.appContext();
            if (ctx == null) {
                return;
            }
            long msgId = longOf(cv.get("msgId"));
            long svrId = longOf(cv.get("msgSvrId"));
            Set<String> ids = loadIds(ctx);
            if (msgId > 0) {
                ids.add("m" + msgId);
            }
            if (svrId > 0) {
                ids.add("s" + svrId);
            }
            ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                    .putStringSet(PREF_KEY, ids).apply();
            pendingTalker = "";
            pendingSince = 0L;
            ChatHook.log("summary image msg recorded: talker=" + talker
                    + " msgId=" + msgId + " msgSvrId=" + svrId);
        } catch (Throwable t) {
            ChatHook.log("summary image msg record error: " + t);
        }
    }

    /** 这条消息是否是自己发出的总结图片 */
    static boolean isSummaryImage(Context ctx, JSONObject m) {
        if (ctx == null || m == null) {
            return false;
        }
        if (m.optInt("isSend", 0) != 1 || (m.optInt("type", 0) & 0xFFFF) != 3) {
            return false;
        }
        long msgId = m.optLong("msgId", 0L);
        long svrId = m.optLong("msgSvrId", 0L);
        Set<String> ids = loadIds(ctx);
        if (msgId > 0 && ids.contains("m" + msgId)) {
            return true;
        }
        if (svrId > 0 && ids.contains("s" + svrId)) {
            return true;
        }
        return matchesLegacy(ctx, m.optLong("ts", 0L));
    }

    private static Set<String> loadIds(Context ctx) {
        Set<String> out = new HashSet<>();
        try {
            Set<String> saved = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
                    .getStringSet(PREF_KEY, null);
            if (saved != null) {
                out.addAll(saved);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 兜底：DailyImageRenderer 保存的文件名是 wxlog_daily_yyyyMMdd_HHmmss.png，
     * 文件名时间就是生成日报的时间；消息时间落在这个时间之后一小段的「自己发的图片」，
     * 基本就是刚发出去的总结图片。
     */
    private static boolean matchesLegacy(Context ctx, long msgTs) {
        if (msgTs <= 0) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - legacyLoadedAt > LEGACY_CACHE_MS) {
            List<Long> times = new ArrayList<>();
            try {
                File base = ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
                File dir = base == null ? null : new File(base, "WxLog");
                File[] files = dir == null ? null : dir.listFiles();
                if (files != null) {
                    SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
                    for (File f1 : files) {
                        String n = f1.getName();
                        if (n == null || !n.startsWith("wxlog_daily_") || !n.endsWith(".png")) {
                            continue;
                        }
                        try {
                            Date d = f.parse(n.substring("wxlog_daily_".length(), n.length() - 4));
                            if (d != null) {
                                times.add(d.getTime());
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            legacyTimes = times;
            legacyLoadedAt = now;
        }
        for (Long t : legacyTimes) {
            if (t != null && msgTs >= t - LEGACY_WINDOW_BEFORE_MS
                    && msgTs <= t + LEGACY_WINDOW_AFTER_MS) {
                return true;
            }
        }
        return false;
    }

    private static int intOf(Object v) {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long longOf(Object v) {
        if (v == null) {
            return 0L;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Throwable t) {
            return 0L;
        }
    }
}
