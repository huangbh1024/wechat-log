package com.huangbh.wxlog;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.DatePicker;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Calendar;
import java.util.List;

/**
 * 微信进程内的弹窗：选日期 → 进度 → 结果预览；以及 AI 设置（Base URL / Model / API Key）。
 */
public final class SummaryUi {
    private SummaryUi() {}

    public static void showStartDialog(final Activity a, final String talker) {
        if (a == null || a.isFinishing()) {
            return;
        }
        final String name = displayName(talker);
        CharSequence[] items = new CharSequence[]{
                "总结今天（默认，全天记录）",
                "选择日期…",
                "AI 设置（Base URL / API Key）",
                "自动总结设置（@我 + 关键词）"
        };
        new AlertDialog.Builder(a)
                .setTitle("是否总结「" + name + "」的聊天记录？")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        Calendar c = Calendar.getInstance();
                        long[] r = SummaryTask.dayRange(c.get(Calendar.YEAR), c.get(Calendar.MONTH),
                                c.get(Calendar.DAY_OF_MONTH));
                        run(a, talker, r[0], r[1]);
                    } else if (which == 1) {
                        pickDate(a, talker);
                    } else if (which == 2) {
                        showAiSettings(a);
                    } else if (which == 3) {
                        showAutoSettings(a, talker);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void pickDate(final Activity a, final String talker) {
        Calendar now = Calendar.getInstance();
        DatePickerDialog d = new DatePickerDialog(a, new DatePickerDialog.OnDateSetListener() {
            @Override
            public void onDateSet(DatePicker view, int y, int m, int d) {
                long[] r = SummaryTask.dayRange(y, m, d);
                run(a, talker, r[0], r[1]);
            }
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH));
        try {
            d.show();
        } catch (Throwable t) {
            toast(a, "打开日期选择失败: " + t);
        }
    }

    private static void run(final Activity a, final String talker, final long startMs, final long endMs) {
        if (a.isFinishing()) {
            return;
        }
        final AlertDialog progress = new AlertDialog.Builder(a)
                .setTitle("正在总结")
                .setMessage("正在读取聊天记录…")
                .setCancelable(false)
                .create();
        try {
            progress.show();
        } catch (Throwable ignored) {
        }
        SummaryTask.execute(a, talker, startMs, endMs, new SummaryTask.Callback() {
            @Override
            public void onProgress(String message) {
                try {
                    progress.setMessage(message);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onSuccess(SummaryTask.Result result) {
                try {
                    progress.dismiss();
                } catch (Throwable ignored) {
                }
                showResultDialog(a, result);
            }

            @Override
            public void onError(String message) {
                try {
                    progress.dismiss();
                } catch (Throwable ignored) {
                }
                try {
                    new AlertDialog.Builder(a)
                            .setTitle("总结失败")
                            .setMessage(message)
                            .setPositiveButton("知道了", null)
                            .show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void showResultDialog(final Activity a, final SummaryTask.Result r) {
        if (a == null || a.isFinishing()) {
            return;
        }
        int pad = dp(a, 16);
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        ImageView iv = new ImageView(a);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setImageBitmap(r.bitmap);
        ScrollView sv = new ScrollView(a);
        sv.addView(iv, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        int h = (int) (a.getResources().getDisplayMetrics().heightPixels * 0.52);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h));

        TextView tv = new TextView(a);
        tv.setPadding(0, pad, 0, 0);
        tv.setText("已保存到：" + r.saved.display
                + "\n点击「发送」把这张日报直接发到「" + r.chatName + "」");
        root.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(a)
                .setTitle(r.chatName + " · " + r.date)
                .setView(root)
                .setPositiveButton("发送", (d, w) -> sendToChat(a, r))
                .setNegativeButton("完成", null)
                .show();
    }

    /** 点「发送」：调微信自己的 SendImgProxyUI 把图片直接发到当前会话 */
    private static void sendToChat(final Activity a, final SummaryTask.Result r) {
        try {
            WeChatSender.sendImage(a, r.talker, r.saved.filePath);
            toast(a, "已发送到「" + r.chatName + "」");
        } catch (Throwable t) {
            toast(a, "直接发送失败：" + t.getMessage());
            WeChatSender.shareFallback(a, "今日群聊日报 " + r.date, r.saved.uri);
        }
    }

    public static void showAiSettings(final Activity a) {
        if (a == null || a.isFinishing()) {
            return;
        }
        AiSettings cur = AiSettings.load(a);
        int pad = dp(a, 16);
        LinearLayout ll = new LinearLayout(a);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(pad, pad, pad, pad);

        final EditText etBase = new EditText(a);
        etBase.setHint("Base URL，如 https://api.deepseek.com");
        etBase.setText(cur.baseUrl);
        etBase.setSingleLine(true);

        final EditText etModel = new EditText(a);
        etModel.setHint("模型名，如 deepseek-chat");
        etModel.setText(cur.model);
        etModel.setSingleLine(true);

        final EditText etKey = new EditText(a);
        etKey.setHint("API Key");
        etKey.setText(cur.apiKey);
        etKey.setSingleLine(true);
        etKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        ll.addView(label(a, "Base URL"));
        ll.addView(etBase);
        ll.addView(label(a, "模型（Model）"));
        ll.addView(etModel);
        ll.addView(label(a, "API Key"));
        ll.addView(etKey);

        new AlertDialog.Builder(a)
                .setTitle("AI 设置")
                .setView(ll)
                .setPositiveButton("保存", (d, w) -> {
                    AiSettings.save(a, etBase.getText().toString(),
                            etModel.getText().toString(), etKey.getText().toString());
                    toast(a, "已保存 AI 设置");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 「@我 + 关键词」自动总结设置。
     * 从聊天页长按菜单进来时带 talker，额外提供「立刻按自动流程试一次」的按钮。
     */
    public static void showAutoSettings(final Activity a, final String talker) {
        if (a == null || a.isFinishing()) {
            return;
        }
        final AutoSettings cur = AutoSettings.load(a);
        int pad = dp(a, 16);
        LinearLayout ll = new LinearLayout(a);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(pad, pad, pad, pad);

        // 微信的对话框主题会把 CheckBox 画成一整个绿色椭圆，这里改用可点击的文字开关
        final boolean[] enabled = {cur.enabled};
        final TextView tvToggle = new TextView(a);
        tvToggle.setText(autoToggleText(enabled[0]));
        tvToggle.setPadding(0, dp(a, 8), 0, dp(a, 8));
        tvToggle.setOnClickListener(v -> {
            enabled[0] = !enabled[0];
            tvToggle.setText(autoToggleText(enabled[0]));
        });

        final EditText etKeyword = new EditText(a);
        etKeyword.setHint("关键词，如 总结");
        etKeyword.setText(cur.keyword);
        etKeyword.setSingleLine(true);

        final EditText etCooldown = new EditText(a);
        etCooldown.setHint("同一群冷却分钟数");
        etCooldown.setText(String.valueOf(cur.cooldownMin));
        etCooldown.setSingleLine(true);
        etCooldown.setInputType(InputType.TYPE_CLASS_NUMBER);

        ll.addView(tvToggle);
        ll.addView(label(a, "触发关键词（消息需同时 @我 且包含该词）"));
        ll.addView(etKeyword);
        ll.addView(label(a, "同一群最短触发间隔（分钟）"));
        ll.addView(etCooldown);

        // 白名单：只读展示 + 一键清空（增删走群里的 @ 命令，好友自动是管理员）
        final TextView tvWhitelist = new TextView(a);
        tvWhitelist.setText(whitelistText(a));
        ll.addView(label(a, "白名单（非好友在白名单内也能 @艾特总结；好友自动为管理员）"));
        ll.addView(tvWhitelist);
        if (!Whitelist.list(a).isEmpty()) {
            TextView tvClear = new TextView(a);
            tvClear.setText("清空白名单（点击）");
            tvClear.setTextColor(0xFF2563EB);
            tvClear.setPadding(0, dp(a, 8), 0, 0);
            tvClear.setOnClickListener(v -> {
                Whitelist.clear(a);
                tvWhitelist.setText("（空）");
                tvClear.setText("已清空");
                tvClear.setEnabled(false);
            });
            ll.addView(tvClear);
        }

        AlertDialog.Builder b = new AlertDialog.Builder(a)
                .setTitle("自动总结设置")
                .setView(ll)
                .setPositiveButton("保存", (d, w) -> {
                    int cd = cur.cooldownMin;
                    try {
                        cd = Integer.parseInt(etCooldown.getText().toString().trim());
                    } catch (Throwable ignored) {
                    }
                    AutoSettings.save(a, enabled[0], etKeyword.getText().toString(), cd);
                    toast(a, "已保存自动总结设置");
                })
                .setNegativeButton("取消", null);
        if (talker != null && !talker.isEmpty()) {
            b.setNeutralButton("立刻试一次", (d, w) -> {
                toast(a, "已触发自动总结（测试）");
                AutoSummary.run(a.getApplicationContext(), talker);
            });
        }
        b.show();
    }

    private static TextView label(Activity a, String text) {
        TextView tv = new TextView(a);
        tv.setText(text);
        tv.setPadding(0, dp(a, 8), 0, 0);
        return tv;
    }

    private static String autoToggleText(boolean on) {
        return "自动总结：" + (on ? "已开启（点击关闭）" : "已关闭（点击开启）")
                + "\n群里有人 @我 并包含关键词时，自动总结当天群聊并把日报图片发到群里"
                + "\n（消息里带时间则只总结该时间段；好友自动为管理员，非好友需在白名单内；"
                + "会过滤触发消息和自己的总结图片）";
    }

    private static String whitelistText(Activity a) {
        List<String> ids = Whitelist.list(a);
        if (ids.isEmpty()) {
            return "（空）";
        }
        StringBuilder sb = new StringBuilder();
        for (String wxid : ids) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            String name = null;
            try {
                name = QueryEngine.displayName(wxid);
            } catch (Throwable ignored) {
            }
            sb.append(name == null || name.isEmpty() ? wxid : name);
        }
        return sb.toString();
    }

    private static String displayName(String talker) {
        String name = null;
        try {
            name = QueryEngine.displayName(talker);
        } catch (Throwable ignored) {
        }
        if (name == null || name.isEmpty()) {
            return talker;
        }
        return name;
    }

    private static int dp(Activity a, int v) {
        return (int) (v * a.getResources().getDisplayMetrics().density);
    }

    private static void toast(Activity a, String msg) {
        try {
            Toast.makeText(a, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
