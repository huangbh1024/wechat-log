package com.huangbh.wxlog;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * AI 配置：Base URL / Model / API Key。
 * 全部由用户在微信内（微信 - 设置 - WxLog AI 设置，或长按表情后的菜单）填写，
 * 保存在微信进程自己的 SharedPreferences 里（文件名 wxlog_prefs），不写死、不落日志。
 */
public final class AiSettings {
    public final String baseUrl;
    public final String model;
    public final String apiKey;

    public AiSettings(String baseUrl, String model, String apiKey) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.model = model == null ? "" : model.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
    }

    public static AiSettings load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        String baseUrl = sp.getString(Config.PREF_AI_BASE_URL, "");
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            baseUrl = Config.DEFAULT_AI_BASE_URL;
        }
        String model = sp.getString(Config.PREF_AI_MODEL, "");
        if (model == null || model.trim().isEmpty()) {
            model = Config.DEFAULT_AI_MODEL;
        }
        String apiKey = sp.getString(Config.PREF_API_KEY, "");
        return new AiSettings(baseUrl, model, apiKey);
    }

    public static void save(Context ctx, String baseUrl, String model, String apiKey) {
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .putString(Config.PREF_AI_BASE_URL, baseUrl == null ? "" : baseUrl.trim())
                .putString(Config.PREF_AI_MODEL, model == null ? "" : model.trim())
                .putString(Config.PREF_API_KEY, apiKey == null ? "" : apiKey.trim())
                .apply();
    }

    public void validate() throws IllegalArgumentException {
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new IllegalArgumentException("Base URL 需要以 http:// 或 https:// 开头");
        }
        if (model.isEmpty()) {
            throw new IllegalArgumentException("Model 不能为空");
        }
        if (apiKey.isEmpty()) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
    }

    /**
     * OpenAI 兼容协议的 chat/completions 地址。
     * 兼容用户填写：https://api.deepseek.com、.../v1、.../v1/chat/completions 等形式。
     */
    public String chatCompletionsUrl() {
        String u = baseUrl;
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (u.endsWith("/chat/completions")) {
            return u;
        }
        if (u.endsWith("/v1")) {
            return u + "/chat/completions";
        }
        return u + "/chat/completions";
    }
}
