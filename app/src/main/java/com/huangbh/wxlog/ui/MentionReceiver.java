package com.huangbh.wxlog.ui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import com.huangbh.wxlog.Config;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 运行在模块 APP 进程：接收微信进程内模块上报的「群聊 @我」事件。
 * 按用户配置（开关、关键词、群白名单、冷却、消息新鲜度）判断是否触发自动总结：
 * 触发后写入 job 文件并向微信进程发起该群的时间段查询，后续由 AutoFlowReceiver 接续。
 *
 * 注意：这里只做触发与查询，不会自动向微信发送任何消息。
 */
public final class MentionReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) {
                return;
            }
            if (!Config.ACTION_MENTION.equals(intent.getAction())) {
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
            final String talkerName = intent.getStringExtra("talkerName");
            final String sender = intent.getStringExtra("sender");
            final String content = intent.getStringExtra("content");
            final long eventTs = intent.getLongExtra("eventTs", 0L);
            if (talker == null || !talker.endsWith("@chatroom") || content == null) {
                return;
            }

            final PendingResult pending = goAsync();
            final Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handle(appCtx, talker, talkerName == null ? "" : talkerName,
                                sender == null ? "" : sender, content, eventTs);
                    } catch (Throwable ignored) {
                    } finally {
                        try {
                            pending.finish();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }, "wxlog-mention-recv").start();
        } catch (Throwable ignored) {
        }
    }

    private static void handle(Context ctx, String talker, String talkerName,
                               String sender, String content, long eventTs) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean(Config.PREF_AUTO_ENABLED, false)) {
            return;
        }
        String keyword = sp.getString(Config.PREF_AUTO_KEYWORD, "总结").trim();
        if (keyword.isEmpty() || !content.contains(keyword)) {
            return;
        }
        int windowMin = 60;
        try {
            windowMin = Integer.parseInt(sp.getString(Config.PREF_AUTO_WINDOW_MIN, "60").trim());
        } catch (Throwable ignored) {
        }
        if (windowMin <= 0 || windowMin > 24 * 60) {
            windowMin = 60;
        }

        // 群白名单（每行/逗号一个：群名称、群备注或 xxx@chatroom）；留空 = 不限
        String whitelist = sp.getString(Config.PREF_AUTO_WHITELIST, "").trim();
        if (!whitelist.isEmpty()) {
            boolean allowed = false;
            for (String token : whitelist.split("[,\\n，]+")) {
                String t = token.trim();
                if (t.isEmpty()) {
                    continue;
                }
                if (talker.equals(t) || (!talkerName.isEmpty()
                        && (talkerName.equals(t) || talkerName.contains(t)))) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                return;
            }
        }

        long nowMs = System.currentTimeMillis();
        long nowSec = nowMs / 1000L;
        long ts = eventTs;
        if (ts > 100_000_000_000L) {
            ts = ts / 1000L;
        }
        if (ts <= 0 || ts > nowSec + 60 || nowSec - ts > Config.AUTO_MAX_EVENT_AGE_SEC) {
            return;
        }

        // 同一群冷却时间，避免刷屏/重复触发
        String cdKey = "auto_last_" + talker;
        long last = sp.getLong(cdKey, 0L);
        if (nowMs - last < Config.AUTO_COOLDOWN_MS) {
            return;
        }
        sp.edit().putLong(cdKey, nowMs).apply();

        String jobId = UUID.randomUUID().toString();
        long startMs = (ts - windowMin * 60L) * 1000L;
        long endMs = ts * 1000L;

        JSONObject job = new JSONObject();
        job.put("jobId", jobId);
        job.put("talker", talker);
        job.put("talkerName", talkerName);
        job.put("sender", sender);
        job.put("keyword", keyword);
        job.put("windowMin", windowMin);
        job.put("eventTs", ts);
        job.put("createdAt", nowMs);
        File jobsDir = new File(ctx.getFilesDir(), "jobs");
        if (!jobsDir.exists()) {
            jobsDir.mkdirs();
        }
        File jobFile = new File(jobsDir, jobId + ".json");
        try (FileOutputStream out = new FileOutputStream(jobFile)) {
            out.write(job.toString().getBytes(StandardCharsets.UTF_8));
        }

        JSONObject req = new JSONObject();
        req.put("talker", talker);
        req.put("start", startMs);
        req.put("end", endMs);
        req.put("limit", 500);

        Intent q = new Intent(Config.ACTION_QUERY);
        q.setPackage(Config.WECHAT_PACKAGE);
        q.putExtra("requestId", jobId);
        q.putExtra("token", Config.TOKEN);
        q.putExtra("request", req.toString());
        ctx.sendBroadcast(q);
    }
}
