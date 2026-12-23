package com.huangbh.wxlog;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「@艾特总结」白名单（微信进程内）。
 *
 * 规则：
 * - 本账号的好友自动视为管理员，可以正常使用 @艾特总结；
 * - 管理员在群里 @本账号 发文字命令即可改白名单，例如：
 *     @本账号 将@某某某 设置为白名单
 *     @本账号 把@某某某 移出白名单
 * - 白名单按 wxid 保存，名单内的非好友也能正常使用 @艾特总结 功能。
 */
final class Whitelist {
    private Whitelist() {}

    static boolean contains(Context ctx, String wxid) {
        if (ctx == null || wxid == null || wxid.isEmpty()) {
            return false;
        }
        return load(ctx).contains(wxid);
    }

    static List<String> list(Context ctx) {
        if (ctx == null) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>(load(ctx));
        Collections.sort(out);
        return out;
    }

    static boolean add(Context ctx, String wxid) {
        if (ctx == null || wxid == null || wxid.isEmpty()) {
            return false;
        }
        LinkedHashSet<String> set = load(ctx);
        if (!set.add(wxid)) {
            return false;
        }
        save(ctx, set);
        return true;
    }

    static boolean remove(Context ctx, String wxid) {
        if (ctx == null || wxid == null || wxid.isEmpty()) {
            return false;
        }
        LinkedHashSet<String> set = load(ctx);
        if (!set.remove(wxid)) {
            return false;
        }
        save(ctx, set);
        return true;
    }

    static void clear(Context ctx) {
        if (ctx == null) {
            return;
        }
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .remove(Config.PREF_WHITELIST)
                .apply();
    }

    private static LinkedHashSet<String> load(Context ctx) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
            Set<String> set = sp.getStringSet(Config.PREF_WHITELIST, null);
            if (set != null) {
                for (String s : set) {
                    if (s != null && !s.isEmpty()) {
                        out.add(s);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void save(Context ctx, Set<String> set) {
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .putStringSet(Config.PREF_WHITELIST, new LinkedHashSet<>(set))
                .apply();
    }

    /**
     * 解析白名单管理命令。传入的应是已经去掉「@本账号」和「@所有人」的正文。
     * 返回 null 表示这不是白名单命令（正文里没有「白名单」或没有增删动词）。
     */
    static Command parseCommand(String bodyNoSelfMentions) {
        if (bodyNoSelfMentions == null) {
            return null;
        }
        String s = bodyNoSelfMentions.trim();
        if (s.isEmpty() || !s.contains("白名单")) {
            return null;
        }
        boolean remove = containsAny(s, REMOVE_WORDS);
        boolean add = containsAny(s, ADD_WORDS);
        if (!remove && !add) {
            return null;
        }
        return new Command(!remove, extractMentionNames(s));
    }

    static final class Command {
        final boolean add;
        final List<String> names;

        Command(boolean add, List<String> names) {
            this.add = add;
            this.names = names == null ? new ArrayList<>() : names;
        }
    }

    private static final String[] ADD_WORDS = new String[]{
            "设置", "设为", "加入", "添加", "加进", "加到", "列为", "放入", "放进", "拉入", "拉进"
    };
    private static final String[] REMOVE_WORDS = new String[]{
            "移出", "移除", "删除", "取消", "去掉", "踢出", "拉黑"
    };
    /** 昵称后面跟着的动作词，用于切掉「@张三设置为白名单」里粘在昵称上的指令部分 */
    private static final String[] CUT_WORDS = new String[]{
            "设置为白名单", "设为白名单", "加入白名单", "添加到白名单", "加到白名单", "列为白名单",
            "移出白名单", "移除白名单", "从白名单", "删除白名单", "取消白名单",
            "白名单", "设置", "设为", "加入", "添加", "移出", "移除", "删除", "取消", "去掉"
    };

    private static boolean containsAny(String s, String[] words) {
        for (String w : words) {
            if (s.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractMentionNames(String s) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            int at = s.indexOf('@', i);
            if (at < 0) {
                break;
            }
            int start = at + 1;
            int end = start;
            while (end < s.length()) {
                char ch = s.charAt(end);
                if (Character.isWhitespace(ch) || ch == '@' || isPunctuation(ch)) {
                    break;
                }
                end++;
            }
            String token = s.substring(start, end);
            int cut = token.length();
            for (String w : CUT_WORDS) {
                int p = token.indexOf(w);
                if (p >= 0 && p < cut) {
                    cut = p;
                }
            }
            token = token.substring(0, cut).trim();
            if (!token.isEmpty() && !out.contains(token)) {
                out.add(token);
            }
            i = end > at ? end : at + 1;
        }
        return out;
    }

    private static boolean isPunctuation(char ch) {
        return ch == ',' || ch == '.' || ch == ':' || ch == ';' || ch == '!'
                || ch == '?' || ch == '，' || ch == '。' || ch == '：' || ch == '；'
                || ch == '！' || ch == '？' || ch == '、' || ch == '）' || ch == ')'
                || ch == '】' || ch == ']' || ch == '》' || ch == '>'
                || ch == '“' || ch == '”' || ch == '"' || ch == '‘' || ch == '’';
    }
}
