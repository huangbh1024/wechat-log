package com.huangbh.wxlog;

/**
 * 全局常量。注意：Config 会被模块 APP 进程和微信进程同时加载，
 * 因此不能引用任何 Xposed API。
 */
public final class Config {
    private Config() {}

    public static final String MODULE_PACKAGE = "com.huangbh.wxlog";
    public static final String WECHAT_PACKAGE = "com.tencent.mm";

    public static final String ACTION_QUERY = "com.huangbh.wxlog.ACTION_QUERY";
    /** 连接诊断：微信进程内模块收到后立即回 pong 状态 */
    public static final String ACTION_PING = "com.huangbh.wxlog.ACTION_PING";
    public static final String ACTION_RESULT = "com.huangbh.wxlog.ACTION_RESULT";
    public static final String ACTION_RESULT_SAVED = "com.huangbh.wxlog.ACTION_RESULT_SAVED";

    /**
     * 骨架阶段用于简单校验调用方的最小令牌。
     * 正式使用前请改成自己的随机字符串，并且不要公开分发模块。
     */
    public static final String TOKEN = "wxlog-local-dev-token-change-me";

    public static final int DEFAULT_LIMIT = 200;
    public static final int MAX_LIMIT = 1000;
    /** 单个广播分片的最大字符数，避免触发 Binder 1MB 事务限制 */
    public static final int CHUNK_CHARS = 48 * 1024;

    public static final String TAG = "WxLog";

    // 模块 APP 本机 SharedPreferences（仅 APP 进程使用）
    public static final String PREFS = "wxlog_prefs";
    public static final String PREF_API_KEY = "ai_api_key";
    public static final String PREF_AI_PROVIDER = "ai_provider";
    public static final String PREF_AI_BASE_URL = "ai_base_url";
    public static final String PREF_AI_MODEL = "ai_model";
    public static final String PREF_AUTO_ENABLED = "auto_enabled";
    public static final String PREF_AUTO_KEYWORD = "auto_keyword";
    public static final String PREF_AUTO_WINDOW_MIN = "auto_window_min";
    public static final String PREF_AUTO_WHITELIST = "auto_whitelist";

    /** 微信群聊 @我 事件广播（WeChat 进程 -> 模块 APP 进程） */
    public static final String ACTION_MENTION = "com.huangbh.wxlog.ACTION_MENTION";
    /** 撤回留痕事件广播（WeChat 进程 -> 模块 APP 进程） */
    public static final String ACTION_REVOKED = "com.huangbh.wxlog.ACTION_REVOKED";
    public static final String ACTION_REVOKED_SAVED = "com.huangbh.wxlog.ACTION_REVOKED_SAVED";
    /** 自动触发冷却时间（同一群两次自动总结的最小间隔） */
    public static final long AUTO_COOLDOWN_MS = 5 * 60 * 1000L;
    /** 超过该秒数的 @ 消息视为历史同步消息，不触发自动总结 */
    public static final long AUTO_MAX_EVENT_AGE_SEC = 180L;
}
