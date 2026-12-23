package com.huangbh.wxlog;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 群聊「@我 + 关键词」自动总结的开关 / 关键词 / 冷却时间。
 * 与 AI 配置存在同一个 SharedPreferences（微信进程自己的 wxlog_prefs）里。
 */
final class AutoSettings {
    final boolean enabled;
    final String keyword;
    final int cooldownMin;

    AutoSettings(boolean enabled, String keyword, int cooldownMin) {
        this.enabled = enabled;
        this.keyword = keyword == null ? "" : keyword.trim();
        this.cooldownMin = cooldownMin <= 0 ? Config.DEFAULT_AUTO_COOLDOWN_MIN : cooldownMin;
    }

    static AutoSettings load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        boolean enabled = sp.getBoolean(Config.PREF_AUTO_ENABLED, true);
        String keyword = sp.getString(Config.PREF_AUTO_KEYWORD, Config.DEFAULT_AUTO_KEYWORD);
        int cooldown = sp.getInt(Config.PREF_AUTO_COOLDOWN_MIN, Config.DEFAULT_AUTO_COOLDOWN_MIN);
        return new AutoSettings(enabled, keyword, cooldown);
    }

    static void save(Context ctx, boolean enabled, String keyword, int cooldownMin) {
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(Config.PREF_AUTO_ENABLED, enabled)
                .putString(Config.PREF_AUTO_KEYWORD, keyword == null ? "" : keyword.trim())
                .putInt(Config.PREF_AUTO_COOLDOWN_MIN,
                        cooldownMin <= 0 ? Config.DEFAULT_AUTO_COOLDOWN_MIN : cooldownMin)
                .apply();
    }
}
