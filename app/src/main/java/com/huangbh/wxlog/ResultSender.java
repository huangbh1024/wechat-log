package com.huangbh.wxlog;

import android.content.Context;
import android.content.Intent;

import de.robv.android.xposed.XposedBridge;

/**
 * 把查询结果 JSON 分片广播回模块 APP（避免超过 Binder 1MB 限制）。
 * 运行在微信进程内。
 */
final class ResultSender {

    private ResultSender() {}

    static void send(Context ctx, String requestId, String json) {
        if (ctx == null || json == null) {
            return;
        }
        try {
            int len = json.length();
            int total = Math.max(1, (len + Config.CHUNK_CHARS - 1) / Config.CHUNK_CHARS);
            for (int idx = 0; idx < total; idx++) {
                int from = idx * Config.CHUNK_CHARS;
                int to = Math.min(len, from + Config.CHUNK_CHARS);
                // 不要把代理对（surrogate pair）拆到两个分片
                if (to < len && to > from + 1 && Character.isHighSurrogate(json.charAt(to - 1))) {
                    to--;
                }
                Intent out = new Intent(Config.ACTION_RESULT);
                out.setPackage(Config.MODULE_PACKAGE);
                out.putExtra("token", Config.TOKEN);
                out.putExtra("requestId", requestId);
                out.putExtra("index", idx);
                out.putExtra("total", total);
                out.putExtra("chunk", json.substring(from, to));
                ctx.sendBroadcast(out);
            }
        } catch (Throwable t) {
            try {
                XposedBridge.log(Config.TAG + ": ResultSender error: " + t);
            } catch (Throwable ignored) {
            }
        }
    }
}
