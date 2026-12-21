package com.huangbh.wxlog.ui;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.huangbh.wxlog.Config;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 极简界面：
 * 1) 填写目标 + 可选时间段 -> 向微信进程内模块发广播 -> 展示聊天记录 JSON；
 * 2) 填写 Anthropic API Key -> 调用 Claude 对最近一次查询结果做总结 -> 本地渲染总结卡片 PNG。
 */
public final class MainActivity extends Activity {

    private static final String PREFS = Config.PREFS;

    private EditText targetInput;
    private EditText startInput;
    private EditText endInput;
    private EditText limitInput;
    private RadioGroup aiProviderGroup;
    private RadioButton aiProviderAnthropic;
    private RadioButton aiProviderOpenAi;
    private EditText aiBaseUrlInput;
    private EditText aiModelInput;
    private EditText apiKeyInput;
    private TextView aiConfigStatusView;
    private boolean loadingAiConfig = false;
    private String lastAiProvider = AiConfig.PROVIDER_ANTHROPIC;
    private CheckBox autoEnabledCheck;
    private EditText autoKeywordInput;
    private EditText autoWindowInput;
    private EditText autoWhitelistInput;
    private TextView autoStatusView;
    private TextView revokedStatusView;
    private Button queryButton;
    private Button aiButton;
    private TextView statusView;
    private TextView outputView;
    private ImageView imageView;
    private ScrollView mainScroll;
    private ScrollView resultScroll;
    private TextView resultTitleView;
    private Button rawToggleButton;
    /** 最近一次成功查询的结果，用于在「简洁列表 / 原始 JSON」之间切换 */
    private JSONObject lastQueryJson;
    private String lastResultPretty;
    private boolean showRawJson = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private String pendingRequestId;
    private boolean pendingIsPing = false;

    /** 最近一次成功查询到的聊天记录 JSON，用于 AI 总结 */
    private JSONObject latestQueryResult;
    private Bitmap lastSummaryBitmap;

    private final BroadcastReceiver revokedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Config.ACTION_REVOKED_SAVED.equals(intent.getAction())) {
                refreshRevokedStatus();
            }
        }
    };

    private final BroadcastReceiver savedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !Config.ACTION_RESULT_SAVED.equals(intent.getAction())) {
                return;
            }
            String rid = intent.getStringExtra("requestId");
            String path = intent.getStringExtra("path");
            if (rid != null && rid.equals(pendingRequestId) && path != null) {
                showResultFile(path);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildRoot());
        loadAiConfig();
        loadAutoSettings();
        requestNotificationPermissionIfNeeded();
        refreshRevokedStatus();
        loadLatestResultIfAny();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAutoStatus();
    }

    private void requestNotificationPermissionIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter f = new IntentFilter(Config.ACTION_RESULT_SAVED);
        IntentFilter f2 = new IntentFilter(Config.ACTION_REVOKED_SAVED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(savedReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(revokedReceiver, f2, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(savedReceiver, f);
            registerReceiver(revokedReceiver, f2);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        try {
            unregisterReceiver(savedReceiver);
        } catch (Throwable ignored) {
        }
        try {
            unregisterReceiver(revokedReceiver);
        } catch (Throwable ignored) {
        }
        handler.removeCallbacksAndMessages(null);
    }

    private View buildRoot() {
        int pad = dp(16);
        // 整个页面放进一个 ScrollView，避免表单控件过多把状态栏/结果区域挤出屏幕。
        // 手指落在结果卡片里时外层不拦截事件，否则内层 ScrollView 永远收不到滑动，卡片就滑不动。
        ScrollView outer = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                try {
                    if (resultScroll != null && ev != null
                            && isPointInside(resultScroll, ev.getRawX(), ev.getRawY())) {
                        return false;
                    }
                } catch (Throwable ignored) {
                }
                return super.onInterceptTouchEvent(ev);
            }
        };
        outer.setFillViewport(true);
        outer.setBackgroundColor(0xFFF7F7F7);
        outer.setPadding(pad, pad, pad, pad);
        outer.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = insets.getSystemWindowInsetTop();
                int bottom = insets.getSystemWindowInsetBottom();
                v.setPadding(pad, pad + top, pad, pad + bottom);
                return insets;
            }
        });
        mainScroll = outer;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        outer.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        root.addView(label("目标（备注名 / 昵称 / 微信号 / 群名称）"));
        targetInput = input("例如：文件传输助手、张三 或 群名称");
        root.addView(targetInput);

        root.addView(label("开始时间（默认当天，可修改；留空表示不限）"));
        startInput = input("yyyy-MM-dd 或 yyyy-MM-dd HH:mm");
        try {
            startInput.setText(LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        } catch (Throwable ignored) {
        }
        root.addView(startInput);

        root.addView(label("结束时间（可选，留空表示至今）"));
        endInput = input("yyyy-MM-dd 或 yyyy-MM-dd HH:mm");
        root.addView(endInput);

        root.addView(label("条数上限（1-1000，默认 50）"));
        limitInput = input("50");
        limitInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(limitInput);

        queryButton = new Button(this);
        queryButton.setText("查询聊天记录");
        queryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onQueryClicked();
            }
        });
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(12);
        root.addView(queryButton, btnLp);

        Button pingButton = new Button(this);
        pingButton.setText("连接诊断（检查模块是否生效）");
        pingButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPingClicked();
            }
        });
        root.addView(pingButton, btnLp);

        root.addView(label("AI 配置（Base URL / Model / API Key 均可在本机修改）"));

        aiProviderGroup = new RadioGroup(this);
        aiProviderGroup.setOrientation(RadioGroup.HORIZONTAL);
        aiProviderAnthropic = new RadioButton(this);
        aiProviderAnthropic.setText("Anthropic 协议");
        aiProviderAnthropic.setId(View.generateViewId());
        aiProviderOpenAi = new RadioButton(this);
        aiProviderOpenAi.setText("OpenAI 兼容（DeepSeek 等）");
        aiProviderOpenAi.setId(View.generateViewId());
        aiProviderGroup.addView(aiProviderAnthropic);
        aiProviderGroup.addView(aiProviderOpenAi);
        root.addView(aiProviderGroup);
        aiProviderGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (loadingAiConfig) {
                    return;
                }
                String newProvider = checkedId == aiProviderOpenAi.getId()
                        ? AiConfig.PROVIDER_OPENAI : AiConfig.PROVIDER_ANTHROPIC;
                if (!newProvider.equals(lastAiProvider)) {
                    String curBase = aiBaseUrlInput.getText().toString().trim();
                    String curModel = aiModelInput.getText().toString().trim();
                    if (curBase.isEmpty() || curBase.equals(AiConfig.defaultBaseUrl(lastAiProvider))) {
                        aiBaseUrlInput.setText(AiConfig.defaultBaseUrl(newProvider));
                    }
                    if (curModel.isEmpty() || curModel.equals(AiConfig.defaultModel(lastAiProvider))) {
                        aiModelInput.setText(AiConfig.defaultModel(newProvider));
                    }
                    lastAiProvider = newProvider;
                }
            }
        });

        root.addView(label("Base URL"));
        aiBaseUrlInput = input("Anthropic: https://api.anthropic.com；DeepSeek: https://api.deepseek.com");
        root.addView(aiBaseUrlInput);

        root.addView(label("Model"));
        aiModelInput = input("例如 claude-opus-5-5 / deepseek-chat / deepseek-4.1");
        root.addView(aiModelInput);

        root.addView(label("API Key（仅保存在本机）"));
        apiKeyInput = input("sk-...");
        apiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKeyInput.setSingleLine(true);
        root.addView(apiKeyInput);

        Button saveAiButton = new Button(this);
        saveAiButton.setText("保存 AI 配置");
        saveAiButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onSaveAiConfig();
            }
        });
        root.addView(saveAiButton, btnLp);

        aiConfigStatusView = new TextView(this);
        aiConfigStatusView.setTextSize(12);
        aiConfigStatusView.setTextColor(0xFF555555);
        aiConfigStatusView.setPadding(0, dp(4), 0, dp(4));
        root.addView(aiConfigStatusView);

        aiButton = new Button(this);
        aiButton.setText("AI 分析总结并生成图片");
        aiButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onAiClicked();
            }
        });
        root.addView(aiButton, btnLp);

        root.addView(label("自动触发（群聊有人 @我 并包含关键词时，自动总结并生成图片）"));
        autoEnabledCheck = new CheckBox(this);
        autoEnabledCheck.setText("启用自动总结（仅生成图片并发通知，不自动发消息）");
        root.addView(autoEnabledCheck);

        root.addView(label("触发关键词（消息内容需包含）"));
        autoKeywordInput = input("总结");
        root.addView(autoKeywordInput);

        root.addView(label("统计时间范围（分钟，统计触发前多久的群聊）"));
        autoWindowInput = input("60");
        autoWindowInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(autoWindowInput);

        root.addView(label("群白名单（群名称或 xxx@chatroom，逗号/换行分隔；留空 = 不限群）"));
        autoWhitelistInput = input("例如：项目讨论群, 家人群");
        root.addView(autoWhitelistInput);

        Button saveAutoButton = new Button(this);
        saveAutoButton.setText("保存自动触发设置");
        saveAutoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onSaveAutoSettings();
            }
        });
        root.addView(saveAutoButton, btnLp);

        autoStatusView = new TextView(this);
        autoStatusView.setTextSize(12);
        autoStatusView.setTextColor(0xFF555555);
        autoStatusView.setPadding(0, dp(4), 0, dp(4));
        root.addView(autoStatusView);

        root.addView(label("防撤回留痕（只记录撤回前原文，不改变微信聊天显示）"));
        Button showRevokedButton = new Button(this);
        showRevokedButton.setText("查看已留痕的撤回消息");
        showRevokedButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showRevokedList();
            }
        });
        root.addView(showRevokedButton, btnLp);

        revokedStatusView = new TextView(this);
        revokedStatusView.setTextSize(12);
        revokedStatusView.setTextColor(0xFF555555);
        revokedStatusView.setPadding(0, dp(4), 0, dp(4));
        root.addView(revokedStatusView);

        statusView = new TextView(this);
        statusView.setText("提示：时间段两项都留空 = 获取最近 N 条记录。");
        statusView.setTextSize(13);
        statusView.setPadding(0, dp(8), 0, dp(8));
        root.addView(statusView);

        // 结果区：固定高度、独立滚动的卡片。
        // 以前结果直接铺在整页 ScrollView 里，消息一多页面就有几千行，想滑回上面的输入框要滑很久。
        LinearLayout resultHeader = new LinearLayout(this);
        resultHeader.setOrientation(LinearLayout.HORIZONTAL);
        resultHeader.setGravity(Gravity.CENTER_VERTICAL);
        resultHeader.setPadding(0, dp(10), 0, 0);

        resultTitleView = new TextView(this);
        resultTitleView.setText("查询结果");
        resultTitleView.setTextSize(13);
        resultTitleView.setTextColor(0xFF333333);
        resultHeader.addView(resultTitleView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        rawToggleButton = new Button(this);
        rawToggleButton.setText("原始 JSON");
        rawToggleButton.setTextSize(12);
        rawToggleButton.setVisibility(View.GONE);
        rawToggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showRawJson = !showRawJson;
                renderResultText();
            }
        });
        resultHeader.addView(rawToggleButton);

        Button toTopButton = new Button(this);
        toTopButton.setText("↑ 顶部");
        toTopButton.setTextSize(12);
        toTopButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    if (resultScroll != null) {
                        resultScroll.fullScroll(View.FOCUS_UP);
                    }
                    if (mainScroll != null) {
                        mainScroll.fullScroll(View.FOCUS_UP);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        resultHeader.addView(toTopButton);
        root.addView(resultHeader);

        resultScroll = new ScrollView(this);
        resultScroll.setBackground(cardBackground());
        resultScroll.setPadding(dp(10), dp(10), dp(10), dp(10));
        resultScroll.setVerticalScrollBarEnabled(true);
        LinearLayout.LayoutParams resultLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(200));
        resultLp.topMargin = dp(6);
        root.addView(resultScroll, resultLp);

        outputView = new TextView(this);
        outputView.setTypeface(Typeface.MONOSPACE);
        outputView.setTextSize(11);
        outputView.setTextIsSelectable(true);
        outputView.setText("（尚无结果）");
        resultScroll.addView(outputView);

        imageView = new ImageView(this);
        imageView.setAdjustViewBounds(true);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        imgLp.topMargin = dp(12);
        root.addView(imageView, imgLp);

        return outer;
    }

    private void scrollToBottom() {
        try {
            if (mainScroll != null) {
                mainScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        mainScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
            if (resultScroll != null) {
                resultScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        resultScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private GradientDrawable cardBackground() {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0xFFFFFFFF);
        gd.setCornerRadius(dp(8));
        gd.setStroke(Math.max(1, dp(1)), 0xFFDDDDDD);
        return gd;
    }

    /** 结果面板高度跟随内容，但最多占屏幕 42%，超出后只在面板内滚动。 */
    private void fitResultScrollHeight() {
        if (resultScroll == null || outputView == null) {
            return;
        }
        outputView.post(new Runnable() {
            @Override
            public void run() {
                try {
                    int pad = resultScroll.getPaddingTop() + resultScroll.getPaddingBottom();
                    int content = outputView.getHeight() + pad;
                    int max = Math.max(dp(160),
                            (int) (getResources().getDisplayMetrics().heightPixels * 0.42f));
                    int h = Math.min(max, Math.max(dp(56), content));
                    ViewGroup.LayoutParams lp = resultScroll.getLayoutParams();
                    if (lp != null && lp.height != h) {
                        lp.height = h;
                        resultScroll.setLayoutParams(lp);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 非查询结果的普通文本输出（pong / 撤回留痕 / AI 总结）。 */
    private void showPlainOutput(String text) {
        lastQueryJson = null;
        lastResultPretty = null;
        if (rawToggleButton != null) {
            rawToggleButton.setVisibility(View.GONE);
        }
        outputView.setText(text);
        fitResultScrollHeight();
    }

    private void renderResultText() {
        try {
            if (lastQueryJson == null) {
                return;
            }
            outputView.setText(showRawJson
                    ? lastResultPretty
                    : formatQueryResult(lastQueryJson));
            if (rawToggleButton != null) {
                rawToggleButton.setText(showRawJson ? "简洁列表" : "原始 JSON");
            }
            fitResultScrollHeight();
        } catch (Throwable ignored) {
        }
    }

    /** 把查询结果渲染成「一行一条消息」的紧凑列表，避免 2 空格缩进的 JSON 把页面撑得很高。 */
    private String formatQueryResult(JSONObject obj) {
        JSONArray msgs = obj.optJSONArray("messages");
        int count = obj.optInt("count", msgs == null ? 0 : msgs.length());
        JSONObject talker = obj.optJSONObject("talker");
        String name = talker == null ? ""
                : talker.optString("name", talker.optString("username", ""));
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(count).append(" 条");
        if (!name.isEmpty()) {
            sb.append(" · ").append(name);
        }
        sb.append('\n');
        if (msgs == null || msgs.length() == 0) {
            sb.append("（没有消息）");
            return sb.toString();
        }
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) {
                continue;
            }
            String time = m.optString("time", "");
            if (time.length() >= 16) {
                time = time.substring(5, 16);
            }
            String sender = m.optString("senderName", "");
            if (sender.isEmpty()) {
                sender = "?";
            }
            String typeName = m.optString("typeName", "");
            String content = m.optString("content", "").replace('\n', ' ');
            if (content.length() > 200) {
                content = content.substring(0, 200) + "…";
            }
            sb.append(i + 1).append(". ").append(time).append("  ")
                    .append(sender).append("  ");
            if (!typeName.isEmpty()) {
                sb.append("[").append(typeName).append("] ");
            }
            sb.append(content).append('\n');
        }
        return sb.toString();
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    private EditText input(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setSingleLine(true);
        return et;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static boolean isPointInside(View v, float rawX, float rawY) {
        if (v == null) {
            return false;
        }
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX < loc[0] + v.getWidth()
                && rawY >= loc[1] && rawY < loc[1] + v.getHeight();
    }

    private AiConfig readAiConfigFromUi() {
        String provider = aiProviderOpenAi.isChecked()
                ? AiConfig.PROVIDER_OPENAI : AiConfig.PROVIDER_ANTHROPIC;
        String baseUrl = aiBaseUrlInput.getText().toString().trim();
        if (baseUrl.isEmpty()) {
            baseUrl = AiConfig.defaultBaseUrl(provider);
        }
        String model = aiModelInput.getText().toString().trim();
        if (model.isEmpty()) {
            model = AiConfig.defaultModel(provider);
        }
        return new AiConfig(provider, baseUrl, model, apiKeyInput.getText().toString().trim());
    }

    private void loadAiConfig() {
        try {
            loadingAiConfig = true;
            AiConfig cfg = AiConfig.load(this);
            if (AiConfig.PROVIDER_OPENAI.equals(cfg.provider)) {
                aiProviderOpenAi.setChecked(true);
            } else {
                aiProviderAnthropic.setChecked(true);
            }
            aiBaseUrlInput.setText(cfg.baseUrl);
            aiModelInput.setText(cfg.model);
            apiKeyInput.setText(cfg.apiKey);
            lastAiProvider = cfg.provider;
            loadingAiConfig = false;
            aiConfigStatusView.setText("当前协议: "
                    + (cfg.isOpenAiCompatible() ? "OpenAI 兼容" : "Anthropic")
                    + " · 模型: " + cfg.model);
        } catch (Throwable ignored) {
            loadingAiConfig = false;
        }
    }

    private void onSaveAiConfig() {
        try {
            AiConfig cfg = readAiConfigFromUi();
            cfg.validate();
            AiConfig.save(this, cfg);
            aiBaseUrlInput.setText(cfg.baseUrl);
            aiModelInput.setText(cfg.model);
            aiConfigStatusView.setText("AI 配置已保存 · 协议: "
                    + (cfg.isOpenAiCompatible() ? "OpenAI 兼容" : "Anthropic")
                    + " · " + cfg.baseUrl + " · 模型: " + cfg.model);
            statusView.setText("AI 配置已保存（仅保存在本机）");
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            aiConfigStatusView.setText("AI 配置无效: " + msg);
            statusView.setText("AI 配置无效: " + msg);
        }
    }

    private void loadAutoSettings() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            autoEnabledCheck.setChecked(sp.getBoolean(Config.PREF_AUTO_ENABLED, false));
            autoKeywordInput.setText(sp.getString(Config.PREF_AUTO_KEYWORD, "总结"));
            autoWindowInput.setText(sp.getString(Config.PREF_AUTO_WINDOW_MIN, "60"));
            autoWhitelistInput.setText(sp.getString(Config.PREF_AUTO_WHITELIST, ""));
        } catch (Throwable ignored) {
        }
    }

    private void onSaveAutoSettings() {
        try {
            boolean enabled = autoEnabledCheck.isChecked();
            String kw = autoKeywordInput.getText().toString().trim();
            if (kw.isEmpty()) {
                kw = "总结";
                autoKeywordInput.setText(kw);
            }
            int wm = 60;
            try {
                wm = Integer.parseInt(autoWindowInput.getText().toString().trim());
            } catch (Throwable ignored) {
            }
            if (wm <= 0 || wm > 1440) {
                wm = 60;
                autoWindowInput.setText("60");
            }
            String wl = autoWhitelistInput.getText().toString().trim();
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Config.PREF_AUTO_ENABLED, enabled)
                    .putString(Config.PREF_AUTO_KEYWORD, kw)
                    .putString(Config.PREF_AUTO_WINDOW_MIN, String.valueOf(wm))
                    .putString(Config.PREF_AUTO_WHITELIST, wl)
                    .apply();
            autoStatusView.setText("自动触发设置已保存" + (enabled ? "（已启用）" : "（未启用）"));
            if (enabled) {
                requestNotificationPermissionIfNeeded();
            }
        } catch (Throwable t) {
            autoStatusView.setText("保存失败: " + t);
        }
    }

    private void refreshRevokedStatus() {
        try {
            if (revokedStatusView == null) {
                return;
            }
            int n = RevokedStore.count(this);
            revokedStatusView.setText("已留痕 " + n + " 条被撤回消息");
        } catch (Throwable ignored) {
        }
    }

    private void showRevokedList() {
        try {
            JSONArray arr = RevokedStore.list(this);
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("count", arr.length());
            resp.put("messages", arr);
            resultTitleView.setText("撤回留痕");
            showPlainOutput(resp.toString(2));
            statusView.setText("已留痕撤回消息共 " + arr.length() + " 条");
            refreshRevokedStatus();
            scrollToBottom();
        } catch (Throwable t) {
            statusView.setText("读取留痕失败: " + t);
        }
    }

    private void refreshAutoStatus() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            String st = sp.getString("last_auto_status", "");
            if (!st.isEmpty() && autoStatusView != null) {
                autoStatusView.setText("最近自动任务: " + st);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // 查询聊天记录
    // ---------------------------------------------------------------------

    private void onQueryClicked() {
        String target = targetInput.getText().toString().trim();
        if (target.isEmpty()) {
            statusView.setText("请先填写目标（备注名/昵称/微信号/群名称）。");
            Toast.makeText(this, "请先填写目标", Toast.LENGTH_SHORT).show();
            return;
        }
        long startMs;
        long endMs;
        boolean hasStart = false;
        boolean hasEnd = false;
        try {
            Long s = parseTime(startInput.getText().toString(), false);
            Long e = parseTime(endInput.getText().toString(), true);
            if (s != null) {
                startMs = s;
                hasStart = true;
            } else {
                startMs = 0;
            }
            if (e != null) {
                endMs = e;
                hasEnd = true;
            } else {
                endMs = 0;
            }
            if (hasStart && hasEnd && startMs > endMs) {
                statusView.setText("开始时间不能晚于结束时间。");
                return;
            }
        } catch (Throwable t) {
            statusView.setText("时间格式错误，请使用 yyyy-MM-dd 或 yyyy-MM-dd HH:mm。");
            return;
        }

        int limit = 50;
        try {
            String ls = limitInput.getText().toString().trim();
            if (!ls.isEmpty()) {
                limit = Integer.parseInt(ls);
            }
        } catch (Throwable ignored) {
        }
        limit = Math.max(1, Math.min(Config.MAX_LIMIT, limit));

        try {
            JSONObject req = new JSONObject();
            req.put("target", target);
            if (hasStart) {
                req.put("start", startMs);
            }
            if (hasEnd) {
                req.put("end", endMs);
            }
            req.put("limit", limit);

            final String id = UUID.randomUUID().toString();
            pendingRequestId = id;
            pendingIsPing = false;
            latestQueryResult = null;

            Intent i = new Intent(Config.ACTION_QUERY);
            i.setPackage(Config.WECHAT_PACKAGE);
            i.putExtra("requestId", id);
            i.putExtra("token", Config.TOKEN);
            i.putExtra("request", req.toString());
            sendBroadcast(i);

            statusView.setText("已发送查询请求，等待微信进程响应…");
            Toast.makeText(this, "已发送查询请求，等待微信响应…", Toast.LENGTH_SHORT).show();
            scrollToBottom();
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (id.equals(pendingRequestId) && !pendingIsPing) {
                        statusView.setText("等待超时。请确认：1) 已在 LSPosed/Vector 中启用本模块并勾选微信；"
                                + "2) 已重启微信并登录；3) 可先点击「连接诊断」或执行 adb logcat -s WxLog 查看模块日志。");
                        Toast.makeText(MainActivity.this, "等待微信进程响应超时", Toast.LENGTH_LONG).show();
                    }
                }
            }, 20000L);
        } catch (Throwable t) {
            statusView.setText("发送请求失败: " + t);
        }
    }

    private void onPingClicked() {
        try {
            final String id = UUID.randomUUID().toString();
            pendingRequestId = id;
            pendingIsPing = true;
            Intent i = new Intent(Config.ACTION_PING);
            i.setPackage(Config.WECHAT_PACKAGE);
            i.putExtra("requestId", id);
            i.putExtra("token", Config.TOKEN);
            sendBroadcast(i);
            statusView.setText("已发送诊断请求，等待微信进程响应…");
            Toast.makeText(this, "已发送诊断请求…", Toast.LENGTH_SHORT).show();
            scrollToBottom();
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (id.equals(pendingRequestId) && pendingIsPing) {
                        statusView.setText("诊断超时：微信进程未响应。请确认：1) 已在 LSPosed/Vector 中启用本模块并勾选微信；"
                                + "2) 已强制停止并重启微信；3) 查看 adb logcat -s WxLog 中是否有 "
                                + "Application.onCreate hook installed / query receiver registered。");
                        Toast.makeText(MainActivity.this, "微信进程未响应诊断请求", Toast.LENGTH_LONG).show();
                    }
                }
            }, 8000L);
        } catch (Throwable t) {
            statusView.setText("发送诊断请求失败: " + t);
        }
    }

    private void showResultFile(String path) {
        try {
            File f = new File(path);
            String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONObject obj = new JSONObject(raw);
            String pretty = obj.toString(2);
            if ("pong".equals(obj.optString("type"))) {
                statusView.setText("诊断成功：微信进程已响应模块。hookInstalled=" + obj.optBoolean("hookInstalled")
                        + "，openHooked=" + obj.optInt("openHooked")
                        + "，insertHooked=" + obj.optBoolean("insertHooked")
                        + "，dbCount=" + obj.optInt("dbCount")
                        + "，微信版本=" + obj.optString("wechatVersion"));
                resultTitleView.setText("连接诊断");
                showPlainOutput(pretty);
                Toast.makeText(this, "模块连接正常", Toast.LENGTH_SHORT).show();
                scrollToBottom();
                return;
            }
            if (obj.optBoolean("ok", false)) {
                statusView.setText("查询成功，共 " + obj.optInt("count", 0) + " 条（已保存到 " + path + "）");
                latestQueryResult = obj;
                lastQueryJson = obj;
                lastResultPretty = pretty;
                showRawJson = false;
                rawToggleButton.setText("原始 JSON");
                rawToggleButton.setVisibility(View.VISIBLE);
                resultTitleView.setText("查询结果 · 共 " + obj.optInt("count", 0) + " 条");
                renderResultText();
            } else {
                String err = obj.optString("error", "未知错误");
                if (obj.has("candidates")) {
                    err += "\n候选: " + obj.optJSONArray("candidates");
                }
                statusView.setText("查询失败: " + err + "（诊断信息见下方 JSON debug 字段）");
                latestQueryResult = null;
                resultTitleView.setText("查询结果");
                showPlainOutput(pretty);
            }
            scrollToBottom();
        } catch (Throwable t) {
            statusView.setText("读取结果失败: " + t);
            Toast.makeText(this, "读取结果失败", Toast.LENGTH_SHORT).show();
        }
    }

    private void loadLatestResultIfAny() {
        try {
            File dir = new File(getFilesDir(), "results");
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) {
                return;
            }
            File newest = null;
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".json")) {
                    continue;
                }
                if (newest == null || f.lastModified() > newest.lastModified()) {
                    newest = f;
                }
            }
            if (newest != null) {
                showResultFile(newest.getAbsolutePath());
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // AI 总结 + 生成图片
    // ---------------------------------------------------------------------

    private void onAiClicked() {
        if (latestQueryResult == null) {
            statusView.setText("请先在上方成功查询一次聊天记录，再进行 AI 总结。");
            return;
        }
        final AiConfig cfg;
        try {
            cfg = readAiConfigFromUi();
            cfg.validate();
            AiConfig.save(this, cfg);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            statusView.setText("AI 配置不完整: " + msg);
            return;
        }

        final JSONObject queryResult = latestQueryResult;
        final Context appCtx = getApplicationContext();
        aiButton.setEnabled(false);
        queryButton.setEnabled(false);
        statusView.setText("正在调用 Claude 分析总结，请稍候（30 秒到 2 分钟）…");

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject summary = AiSummaryEngine.summarize(appCtx, cfg, queryResult);
                    final Bitmap bmp = SummaryImageRenderer.render(summary);
                    final String where = SummaryImageRenderer.savePng(appCtx, bmp);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            finishAiSuccess(summary, bmp, where);
                        }
                    });
                } catch (final Throwable t) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            aiButton.setEnabled(true);
                            queryButton.setEnabled(true);
                            String msg = t.getMessage();
                            if (msg == null || msg.isEmpty()) {
                                msg = t.getClass().getSimpleName();
                            }
                            statusView.setText("AI 分析失败: " + msg);
                        }
                    });
                }
            }
        }, "wxlog-ai").start();
    }

    private void finishAiSuccess(JSONObject summary, Bitmap bmp, String where) {
        aiButton.setEnabled(true);
        queryButton.setEnabled(true);
        lastSummaryBitmap = bmp;
        imageView.setImageBitmap(bmp);
        try {
            resultTitleView.setText("AI 总结");
            showPlainOutput(summary.toString(2));
        } catch (Throwable ignored) {
        }
        statusView.setText("AI 总结完成，图片已保存到 " + where);
        Toast.makeText(this, "总结图片已生成", Toast.LENGTH_SHORT).show();
        scrollToBottom();
    }

    private static Long parseTime(String raw, boolean isEnd) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        LocalDateTime dt;
        if (s.matches("\\d{4}-\\d{2}-\\d{2}")) {
            LocalDate d = LocalDate.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd"));
            dt = d.atStartOfDay();
            if (isEnd) {
                dt = d.plusDays(1).atStartOfDay().minusSeconds(1);
            }
        } else if (s.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) {
            dt = LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } else {
            dt = LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            if (isEnd) {
                dt = dt.withSecond(59);
            }
        }
        return dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}
