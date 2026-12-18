package com.huangbh.wxlog.ui;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;

import com.huangbh.wxlog.Config;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 自动流程接续：当 MentionReceiver 发起的查询结果落盘后，
 * 1) 读取 job 与查询结果；
 * 2) 调用 Claude 总结；
 * 3) 本地渲染总结图片并保存；
 * 4) 发送系统通知，点击通知会打开 ShareActivity 调起微信分享面板（用户手动选择目标群）。
 *
 * 说明：本骨架不 hook 微信发送接口自动发消息，避免高版本适配与账号风控风险。
 */
public final class AutoFlowReceiver extends BroadcastReceiver {
    private static final String CHANNEL_ID = "wxlog_auto";

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) {
                return;
            }
            if (!Config.ACTION_RESULT_SAVED.equals(intent.getAction())) {
                return;
            }
            final String requestId = intent.getStringExtra("requestId");
            if (requestId == null || requestId.contains("/") || requestId.contains("..")) {
                return;
            }
            final Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            File jobFile = new File(new File(appCtx.getFilesDir(), "jobs"), requestId + ".json");
            if (!jobFile.isFile()) {
                // 普通手动查询，不归自动流程处理
                return;
            }
            final String resultPath = intent.getStringExtra("path");

            final PendingResult pending = goAsync();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        process(appCtx, jobFile, requestId, resultPath);
                    } catch (Throwable t) {
                        notifyFailure(appCtx, "自动总结失败", safeMessage(t));
                    } finally {
                        try {
                            jobFile.delete();
                        } catch (Throwable ignored) {
                        }
                        try {
                            pending.finish();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }, "wxlog-auto").start();
        } catch (Throwable ignored) {
        }
    }

    private static void process(Context ctx, File jobFile, String jobId, String resultPath) throws Exception {
        JSONObject job = new JSONObject(new String(Files.readAllBytes(jobFile.toPath()), StandardCharsets.UTF_8));
        String groupName = job.optString("talkerName", job.optString("talker", "群聊"));
        String talker = job.optString("talker", "");

        File resultFile = resultPath != null ? new File(resultPath)
                : new File(new File(ctx.getFilesDir(), "results"), jobId + ".json");
        if (!resultFile.isFile()) {
            notifyFailure(ctx, "自动总结失败", "未拿到群聊查询结果");
            setStatus(ctx, "自动总结失败：未拿到群聊查询结果");
            return;
        }
        JSONObject result = new JSONObject(new String(Files.readAllBytes(resultFile.toPath()), StandardCharsets.UTF_8));
        if (!result.optBoolean("ok", false)) {
            String err = result.optString("error", "查询失败");
            notifyFailure(ctx, "自动总结失败", err);
            setStatus(ctx, "自动总结失败：" + err);
            return;
        }
        if (result.optInt("count", 0) == 0) {
            notifyFailure(ctx, "自动总结失败", "该时间段内没有可总结的消息");
            setStatus(ctx, "自动总结失败：该时间段内没有可总结的消息");
            return;
        }

        AiConfig cfg = AiConfig.load(ctx);
        try {
            cfg.validate();
        } catch (Throwable t) {
            String msg = "AI 配置不完整: " + t.getMessage();
            notifyFailure(ctx, "自动总结失败", msg);
            setStatus(ctx, "自动总结失败：" + msg);
            return;
        }

        JSONObject summary = AiSummaryEngine.summarize(ctx, cfg, result);
        Bitmap bitmap = SummaryImageRenderer.render(summary);
        SummaryImageRenderer.SavedImage saved;
        try {
            saved = SummaryImageRenderer.savePngEx(ctx, bitmap);
        } finally {
            bitmap.recycle();
        }

        String caption = "群聊总结 · " + groupName;
        String title = "群聊总结已生成";
        String text = "点击发送到「" + groupName + "」";
        notifyShare(ctx, title, text, saved, caption, groupName);
        setStatus(ctx, "已生成「" + groupName + "」总结图片：" + saved.display + "（点击通知发送）");
    }

    private static void notifyShare(Context ctx, String title, String text,
                                    SummaryImageRenderer.SavedImage saved,
                                    String caption, String groupName) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "WxLog 自动总结",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("群聊 @我 触发自动总结后提醒发送图片");
                nm.createNotificationChannel(ch);
            }

            Intent share = new Intent(ctx, ShareActivity.class);
            share.putExtra("image_uri", saved.uri.toString());
            share.putExtra("caption", caption);
            share.putExtra("group_name", groupName);
            share.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(ctx, groupName.hashCode(), share,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text + "\n图片已保存到相册，点击后选择要发送的微信群。"))
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(groupName.hashCode(), b.build());
        } catch (Throwable t) {
            setStatus(ctx, "图片已生成，但通知发送失败: " + safeMessage(t));
        }
    }

    private static void notifyFailure(Context ctx, String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "WxLog 自动总结",
                        NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true);
            nm.notify((title + text).hashCode(), b.build());
        } catch (Throwable ignored) {
        }
    }

    private static void setStatus(Context ctx, String status) {
        try {
            ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
                    .edit().putString("last_auto_status", status).apply();
        } catch (Throwable ignored) {
        }
    }

    private static String safeMessage(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }
}
