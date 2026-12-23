package com.huangbh.wxlog;

import android.content.Context;
import android.widget.Toast;

/**
 * 「@我 + 关键词」自动流程：总结该群指定时间段（没指定时默认今天 00:00 ~ 23:59）的聊天记录
 * → 渲染日报图片 → 用微信自己的 SendImgProxyUI 直接把图片发回这个群（不再需要用户点按钮）。
 *
 * 全程在微信进程内执行。所有回调都在主线程（SummaryTask 统一 post 到主 Handler）。
 */
final class AutoSummary {
    private AutoSummary() {}

    static void run(final Context context, final String talker) {
        final long[] range = SummaryTask.todayRange();
        run(context, talker, range[0], range[1], 0L);
    }

    /**
     * @param excludeMsgId 触发本次总结的那条「@我」消息的 msgId（总结时排除掉），0 表示不排除
     */
    static void run(final Context context, final String talker,
                    final long startMs, final long endMs, final long excludeMsgId) {
        run(context, talker, startMs, endMs, excludeMsgId, null);
    }

    /**
     * @param askerName 提出总结的人的显示名，失败时会以「@askerName 自动总结失败：…」的文本回给群里；
     *                  null / 空 表示不回文本（例如设置页里的「立刻试一次」）
     */
    static void run(final Context context, final String talker,
                    final long startMs, final long endMs, final long excludeMsgId,
                    final String askerName) {
        if (context == null || talker == null || talker.isEmpty()) {
            return;
        }
        SummaryTask.execute(context, talker, startMs, endMs, excludeMsgId, new SummaryTask.Callback() {
            @Override
            public void onProgress(String message) {
                ChatHook.log("auto summary progress: " + message);
            }

            @Override
            public void onSuccess(SummaryTask.Result result) {
                try {
                    WeChatSender.sendImageAuto(result.talker, result.saved.filePath);
                    ChatHook.log("auto summary image sent: talker=" + result.talker);
                    toast(context, "群聊日报已发送到「" + result.chatName + "」");
                } catch (Throwable t) {
                    ChatHook.log("auto summary send failed: " + t);
                    toast(context, "自动发送图片失败：" + t.getMessage());
                    replyError(context, talker, askerName, "日报已生成，但发送图片失败：" + t.getMessage());
                }
            }

            @Override
            public void onError(String message) {
                ChatHook.log("auto summary failed: " + message);
                toast(context, "自动总结失败：" + message);
                replyError(context, talker, askerName, message);
            }
        });
    }

    /**
     * 出错时用文本回群里 @ 提出总结的人，把报错原因说清楚：
     * 「@显示名 + U+2005 + 自动总结失败：原因」——U+2005 是微信 @ 提及后面的分隔符。
     */
    private static void replyError(Context ctx, String talker, String askerName, String message) {
        try {
            if (askerName == null || askerName.isEmpty()) {
                return;
            }
            String text = "@" + askerName + "\u2005" + "自动总结失败：" + oneLine(message);
            WeChatSender.sendText(talker, text);
            ChatHook.log("auto summary error reply: talker=" + talker);
        } catch (Throwable t) {
            ChatHook.log("auto summary error reply failed: " + t);
        }
    }

    /** 把报错信息压成一行短句（去掉 HTML 标签、折叠空白、截断） */
    private static String oneLine(String s) {
        String t = s == null ? "" : s.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) {
            t = "未知错误";
        }
        return t.length() <= 160 ? t : t.substring(0, 160) + "…";
    }

    private static void toast(Context ctx, String msg) {
        try {
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
