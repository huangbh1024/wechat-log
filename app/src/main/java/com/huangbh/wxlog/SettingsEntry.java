package com.huangbh.wxlog;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 在微信「设置」页底部加一行「WxLog AI 设置」入口，点击弹出 Base URL / Model / API Key 的设置框。
 * 只往当前 Activity 的 content 里加一个我们自己的 TextView，不改微信原有任何逻辑。
 */
final class SettingsEntry {
    private SettingsEntry() {}

    private static final String TAG_VIEW = "wxlog_ai_settings_entry";
    private static volatile boolean installed = false;

    static void install(ClassLoader loader) {
        if (installed || loader == null) {
            return;
        }
        installed = true;
        // 微信 8.0.79 的「设置」页是 setting_new 架构，入口页为 MainSettingsUI（兼容旧版常见页）
        String[] candidates = new String[]{
                "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI",
                "com.tencent.mm.plugin.setting.ui.setting_new.CommonSettingsUI",
                "com.tencent.mm.ui.MMSettingUI"
        };
        for (String cls : candidates) {
            try {
                Class<?> c = XposedHelpers.findClass(cls, loader);
                XposedBridge.hookAllMethods(c, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object o = param.thisObject;
                            if (o instanceof Activity) {
                                addEntry((Activity) o);
                            }
                        } catch (Throwable t) {
                            ChatHook.log("settings entry add failed: " + t);
                        }
                    }
                });
                ChatHook.log("settings entry hooked: " + cls);
            } catch (Throwable t) {
                ChatHook.log("settings entry hook skip " + cls + ": " + t);
            }
        }
    }

    private static void addEntry(final Activity a) {
        if (a == null || a.isFinishing()) {
            return;
        }
        View contentView = a.findViewById(android.R.id.content);
        if (!(contentView instanceof ViewGroup)) {
            return;
        }
        ViewGroup content = (ViewGroup) contentView;
        if (content.findViewWithTag(TAG_VIEW) != null) {
            return;
        }
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setTag(TAG_VIEW);
        box.addView(entryView(a, "WxLog AI 设置（Base URL / API Key）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    SummaryUi.showAiSettings(a);
                } catch (Throwable t) {
                    ChatHook.log("showAiSettings failed: " + t);
                }
            }
        }));
        box.addView(entryView(a, "WxLog 自动总结设置（@我 + 关键词）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    SummaryUi.showAutoSettings(a, null);
                } catch (Throwable t) {
                    ChatHook.log("showAutoSettings failed: " + t);
                }
            }
        }));
        if (content instanceof FrameLayout) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM;
            content.addView(box, lp);
        } else {
            content.addView(box, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private static TextView entryView(Activity a, String text, View.OnClickListener l) {
        float density = a.getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);
        TextView tv = new TextView(a);
        tv.setText(text);
        tv.setTextSize(16);
        tv.setTextColor(0xFF2563EB);
        tv.setBackgroundColor(0xFFEDEFF2);
        tv.setPadding(pad, pad, pad, pad);
        tv.setOnClickListener(l);
        return tv;
    }
}
