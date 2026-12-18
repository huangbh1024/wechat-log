package com.huangbh.wxlog.ui;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 撤回消息留痕存储：APP 私有目录 files/revoked/revoked.jsonl，一行一条 JSON。
 * 只保存在模块 APP 本机，不落微信目录、不写日志。
 */
public final class RevokedStore {
    private RevokedStore() {}

    private static final Object LOCK = new Object();
    private static final Set<String> KEYS = new HashSet<>();
    private static boolean loaded = false;

    private static File storeFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), "revoked"), "revoked.jsonl");
    }

    /**
     * 追加一条留痕；按 msgSvrId / msgId 去重。返回 true 表示新增。
     */
    public static boolean add(Context ctx, JSONObject entry) {
        if (ctx == null || entry == null) {
            return false;
        }
        synchronized (LOCK) {
            try {
                File f = storeFile(ctx);
                loadIfNeeded(f);
                String key = keyOf(entry);
                if (KEYS.contains(key)) {
                    return false;
                }
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write((entry.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                }
                KEYS.add(key);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    /**
     * 返回全部留痕，最新的在前。
     */
    public static JSONArray list(Context ctx) {
        synchronized (LOCK) {
            JSONArray arr = new JSONArray();
            if (ctx == null) {
                return arr;
            }
            File f = storeFile(ctx);
            if (!f.isFile()) {
                return arr;
            }
            List<JSONObject> items = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) {
                        continue;
                    }
                    try {
                        items.add(new JSONObject(line));
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            for (int i = items.size() - 1; i >= 0; i--) {
                arr.put(items.get(i));
            }
            return arr;
        }
    }

    public static int count(Context ctx) {
        return list(ctx).length();
    }

    private static void loadIfNeeded(File f) {
        if (loaded) {
            return;
        }
        loaded = true;
        if (!f.isFile()) {
            return;
        }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    KEYS.add(keyOf(new JSONObject(line)));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String keyOf(JSONObject e) {
        long svr = e.optLong("msgSvrId", 0L);
        long mid = e.optLong("msgId", 0L);
        String talker = e.optString("talker", "");
        if (svr != 0L) {
            return "s:" + talker + ":" + svr;
        }
        if (mid != 0L) {
            return "i:" + talker + ":" + mid;
        }
        return "t:" + talker + ":" + e.optLong("ts", 0L) + ":" + e.optString("content", "").hashCode();
    }
}
