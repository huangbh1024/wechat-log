package com.huangbh.wxlog;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 模块 App 自己的界面：只做使用说明。
 * 所有功能都在微信进程内运行（LSPosed 注入），这里不需要配置任何东西。
 */
public class InfoActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        ScrollView sv = new ScrollView(this);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("WxLog · 微信内 AI 总结");
        title.setTextSize(22);
        ll.addView(title);

        TextView body = new TextView(this);
        body.setTextSize(15);
        body.setPadding(0, pad, 0, 0);
        body.setText(
                "本模块完全在微信进程内运行，不再需要和本 App 跨进程通信。\n\n"
                        + "使用步骤：\n"
                        + "1. 在 LSPosed / Vector 中启用 WxLog，作用域勾选微信；强制停止并重新打开微信。\n"
                        + "2. 微信 → 我 → 设置 → 最下方「WxLog AI 设置」：填写 Base URL、模型、API Key。\n"
                        + "3. 在任意聊天 / 群聊里，长按输入框右侧的「表情」按钮约 0.4 秒，会弹出「总结」对话框。\n"
                        + "4. 可选择「总结今天（默认）」或「选择日期…」，AI 总结完成后图片保存到相册 Pictures/WxLog/。\n\n"
                        + "自动总结（@我 + 关键词）：\n"
                        + "群里有人 @你 并且消息里包含关键词（默认「总结」）时，会自动总结该群当天的聊天记录"
                        + "（消息里带时间就只总结那段时间，如「总结昨天」「总结 12月20日下午2点到4点」「总结最近两小时」），"
                        + "并把生成的日报图片直接发回该群；同一个群默认 5 分钟内只触发一次。\n"
                        + "发送者是本账号好友时自动视为管理员，可直接使用；非好友只有在白名单内才能使用，"
                        + "否则只回一条文本说明不支持。\n"
                        + "管理员可以在群里 @本账号 发命令改白名单，例如「@本账号 将@某某某 设置为白名单」"
                        + "或「@本账号 将@某某某 移出白名单」。\n"
                        + "参与总结的聊天记录会过滤掉触发的那条 @ 消息和自己发过的总结图片。\n"
                        + "可在「长按表情 → 自动总结设置」或 微信 → 设置 → 最下方「WxLog 自动总结设置」里"
                        + "修改关键词 / 冷却时间，或关闭这个功能。\n\n"
                        + "说明：AI 接口使用 OpenAI 兼容的 /chat/completions 协议；"
                        + "API Key 只保存在微信进程自己的私有存储里，不会写日志、不会上传到其它地方。");
        ll.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        sv.addView(ll);
        setContentView(sv);
    }
}
