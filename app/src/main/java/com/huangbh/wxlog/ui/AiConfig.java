package com.huangbh.wxlog.ui;

import android.content.Context;
import android.content.SharedPreferences;

import com.huangbh.wxlog.Config;

/**
 * AI 接口配置：协议类型、Base URL、模型名、API Key 全部由用户在 APP 内填写，
 * 保存在本机 SharedPreferences，不写死、不写入日志。
 */
public final class AiConfig {
    public static final String PROVIDER_ANTHROPIC = "anthropic";
    public static final String PROVIDER_OPENAI = "openai";

    public static final String DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com";
    public static final String DEFAULT_ANTHROPIC_MODEL = "claude-opus-5-5";
    public static final String DEFAULT_OPENAI_BASE_URL = "https://api.deepseek.com";
    public static final String DEFAULT_OPENAI_MODEL = "deepseek-chat";

    public final String provider;
    public final String baseUrl;
    public final String model;
    public final String apiKey;

    public AiConfig(String provider, String baseUrl, String model, String apiKey) {
        this.provider = normalizeProvider(provider);
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.model = model == null ? "" : model.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
    }

    public static String normalizeProvider(String p) {
        return PROVIDER_OPENAI.equalsIgnoreCase(p) ? PROVIDER_OPENAI : PROVIDER_ANTHROPIC;
    }

    public static String defaultBaseUrl(String provider) {
        return PROVIDER_OPENAI.equals(normalizeProvider(provider))
                ? DEFAULT_OPENAI_BASE_URL : DEFAULT_ANTHROPIC_BASE_URL;
    }

    public static String defaultModel(String provider) {
        return PROVIDER_OPENAI.equals(normalizeProvider(provider))
                ? DEFAULT_OPENAI_MODEL : DEFAULT_ANTHROPIC_MODEL;
    }

    public boolean isOpenAiCompatible() {
        return PROVIDER_OPENAI.equals(provider);
    }

    public static AiConfig load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        String provider = normalizeProvider(sp.getString(Config.PREF_AI_PROVIDER, PROVIDER_ANTHROPIC));
        String baseUrl = sp.getString(Config.PREF_AI_BASE_URL, "");
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            baseUrl = defaultBaseUrl(provider);
        }
        String model = sp.getString(Config.PREF_AI_MODEL, "");
        if (model == null || model.trim().isEmpty()) {
            model = defaultModel(provider);
        }
        String apiKey = sp.getString(Config.PREF_API_KEY, "");
        if (apiKey == null || apiKey.trim().isEmpty()) {
            // 兼容旧版本保存的密钥键名
            apiKey = sp.getString("anthropic_api_key", "");
        }
        return new AiConfig(provider, baseUrl, model, apiKey);
    }

    public static void save(Context ctx, AiConfig cfg) {
        ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .putString(Config.PREF_AI_PROVIDER, cfg.provider)
                .putString(Config.PREF_AI_BASE_URL, cfg.baseUrl)
                .putString(Config.PREF_AI_MODEL, cfg.model)
                .putString(Config.PREF_API_KEY, cfg.apiKey)
                .apply();
    }

    public void validate() throws IllegalArgumentException {
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new IllegalArgumentException("Base URL 必须以 http:// 或 https:// 开头");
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

    /**
     * Anthropic SDK 需要站点根地址（由 SDK 自己拼 /v1/messages），
     * 这里容错用户误填的尾部 "/" 或 "/v1"。
     */
    public String anthropicBaseUrl() {
        String u = baseUrl;
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (u.endsWith("/v1")) {
            u = u.substring(0, u.length() - 3);
        }
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }
}
