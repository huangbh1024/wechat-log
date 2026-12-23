package com.huangbh.wxlog;

/**
 * 全局常量。注意：Config 会被模块 APP 进程和微信进程同时加载，
 * 因此不能引用任何 Xposed API。
 */
public final class Config {
    private Config() {}

    public static final String MODULE_PACKAGE = "com.huangbh.wxlog";
    public static final String WECHAT_PACKAGE = "com.tencent.mm";
    public static final String TAG = "WxLog";

    public static final int DEFAULT_LIMIT = 200;
    public static final int MAX_LIMIT = 1000;

    // 微信进程内保存 AI 配置用的 SharedPreferences（微信自己的私有目录，文件名独立）
    public static final String PREFS = "wxlog_prefs";
    public static final String PREF_API_KEY = "ai_api_key";
    public static final String PREF_AI_BASE_URL = "ai_base_url";
    public static final String PREF_AI_MODEL = "ai_model";

    public static final String DEFAULT_AI_BASE_URL = "https://api.deepseek.com";
    public static final String DEFAULT_AI_MODEL = "deepseek-chat";

    // 群聊「@我 + 关键词」自动总结（与 AI 配置同一个 SharedPreferences 文件，微信进程内）
    public static final String PREF_AUTO_ENABLED = "auto_enabled";
    public static final String PREF_AUTO_KEYWORD = "auto_keyword";
    public static final String PREF_AUTO_COOLDOWN_MIN = "auto_cooldown_min";
    // 「@艾特总结」白名单：保存被授权用户的 wxid（StringSet）
    public static final String PREF_WHITELIST = "auto_whitelist";

    public static final String DEFAULT_AUTO_KEYWORD = "总结";
    public static final int DEFAULT_AUTO_COOLDOWN_MIN = 5;

    /** 聊天界面 Intent 里带会话 username 的 extra（微信长期沿用的键名） */
    public static final String EXTRA_CHAT_USER = "Chat_User";

    /** 触发「总结」的长按时长（毫秒），必须小于系统 ViewConfiguration 的长按阈值（约 500ms） */
    public static final long LONG_PRESS_MS = 380L;

    /** 单次总结最多拉取的消息条数（分页拉取，避免超长提示词） */
    public static final int SUMMARY_MAX_MESSAGES = 2000;
}
