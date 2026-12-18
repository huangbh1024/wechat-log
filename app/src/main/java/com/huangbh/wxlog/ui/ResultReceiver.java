package com.huangbh.wxlog.ui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.huangbh.wxlog.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行在模块 APP 进程，接收微信进程内模块分片回传的结果，拼装后写入私有目录并通知界面。
 */
public final class ResultReceiver extends BroadcastReceiver {

    private static final Map<String, Chunks> PENDING = new ConcurrentHashMap<>();

    private static final class Chunks {
        final String[] parts;
        int got = 0;

        Chunks(int total) {
            this.parts = new String[total];
        }

        synchronized String offer(int index, String chunk) {
            if (index < 0 || index >= parts.length) {
                return null;
            }
            if (parts[index] == null) {
                parts[index] = chunk;
                got++;
            }
            if (got < parts.length) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (p == null) {
                    return null;
                }
                sb.append(p);
            }
            return sb.toString();
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) {
                return;
            }
            if (!Config.ACTION_RESULT.equals(intent.getAction())) {
                return;
            }
            if (!Config.TOKEN.equals(intent.getStringExtra("token"))) {
                return;
            }
            String id = intent.getStringExtra("requestId");
            String chunk = intent.getStringExtra("chunk");
            int index = intent.getIntExtra("index", -1);
            int total = intent.getIntExtra("total", -1);
            if (id == null || chunk == null || index < 0 || total <= 0 || index >= total) {
                return;
            }
            Chunks c = PENDING.get(id);
            if (c == null) {
                Chunks created = new Chunks(total);
                Chunks prev = PENDING.putIfAbsent(id, created);
                c = prev != null ? prev : created;
            }
            if (c.parts.length != total) {
                PENDING.remove(id);
                return;
            }
            String full = c.offer(index, chunk);
            if (full == null) {
                return;
            }
            PENDING.remove(id);
            writeAndNotify(context, id, full);
        } catch (Throwable ignored) {
            // 广播接收器绝不崩溃
        }
    }

    private static void writeAndNotify(Context context, String requestId, String json) {
        try {
            File dir = new File(context.getFilesDir(), "results");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String safeId = requestId.replaceAll("[^a-zA-Z0-9_\\-]", "_");
            File file = new File(dir, safeId + ".json");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
            Intent done = new Intent(Config.ACTION_RESULT_SAVED);
            done.setPackage(context.getPackageName());
            done.putExtra("requestId", requestId);
            done.putExtra("path", file.getAbsolutePath());
            context.sendBroadcast(done);
        } catch (Throwable ignored) {
        }
    }
}
