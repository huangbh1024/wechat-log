package com.huangbh.wxlog.ui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.huangbh.wxlog.Config;
import com.huangbh.wxlog.MessageParser;

import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 运行在模块 APP 进程：接收微信进程内模块上报的「消息被撤回」事件，
 * 渲染文本后写入本地留痕存储，并通知界面刷新。
 *
 * 说明：留痕只复制原文到模块侧，不改变微信聊天窗口的撤回显示。
 */
public final class RevokedReceiver extends BroadcastReceiver {

    private static final DateTimeFormatter REVOKED_AT_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) {
                return;
            }
            if (!Config.ACTION_REVOKED.equals(intent.getAction())) {
                return;
            }
            if (!Config.TOKEN.equals(intent.getStringExtra("token"))) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 34) {
                String from = getSentFromPackage();
                if (from != null && !Config.WECHAT_PACKAGE.equals(from)
                        && !"com.android.shell".equals(from)) {
                    return;
                }
            }
            final String talker = intent.getStringExtra("talker");
            final String body = intent.getStringExtra("content");
            if (talker == null || body == null) {
                return;
            }
            final String talkerName = safe(intent.getStringExtra("talkerName"), talker);
            final String sender = safe(intent.getStringExtra("sender"), "");
            final String senderName = safe(intent.getStringExtra("senderName"), "");
            final int type = intent.getIntExtra("type", 1);
            final long ts = normalizeSeconds(intent.getLongExtra("eventTs", 0L));
            final long msgSvrId = intent.getLongExtra("msgSvrId", 0L);
            final long msgId = intent.getLongExtra("msgId", 0L);
            final long revokedAt = intent.getLongExtra("revokedAt", System.currentTimeMillis());
            final String replaceMsg = safe(intent.getStringExtra("replaceMsg"), "");

            final PendingResult pending = goAsync();
            final Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONObject entry = new JSONObject();
                        entry.put("talker", talker);
                        entry.put("talkerName", talkerName);
                        entry.put("sender", sender);
                        entry.put("senderName", senderName);
                        entry.put("type", type);
                        entry.put("typeName", MessageParser.typeName(type));
                        entry.put("ts", ts);
                        entry.put("time", MessageParser.formatTime(ts));
                        entry.put("content", MessageParser.render(type, body));
                        entry.put("raw", MessageParser.truncate(body, 20_000));
                        entry.put("msgSvrId", msgSvrId);
                        entry.put("msgId", msgId);
                        entry.put("revokedAt", revokedAt);
                        entry.put("revokedTime", REVOKED_AT_FMT.format(Instant.ofEpochMilli(revokedAt)));
                        entry.put("replaceMsg", replaceMsg);
                        boolean added = RevokedStore.add(appCtx, entry);
                        if (added) {
                            Intent done = new Intent(Config.ACTION_REVOKED_SAVED);
                            done.setPackage(appCtx.getPackageName());
                            done.putExtra("talker", talker);
                            done.putExtra("count", RevokedStore.count(appCtx));
                            appCtx.sendBroadcast(done);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try {
                            pending.finish();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }, "wxlog-revoked-recv").start();
        } catch (Throwable ignored) {
        }
    }

    private static long normalizeSeconds(long t) {
        if (t <= 0L) {
            return System.currentTimeMillis() / 1000L;
        }
        if (t > 100_000_000_000L) {
            return t / 1000L;
        }
        return t;
    }

    private static String safe(String v, String fallback) {
        return (v == null || v.isEmpty()) ? fallback : v;
    }
}
