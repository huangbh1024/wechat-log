package com.huangbh.wxlog.ui;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/**
 * 由自动总结通知点击后拉起：携带图片 content:// URI 调起微信分享界面。
 * 用户需要在微信分享界面里选择目标群并确认发送——不直接 hook 微信发送接口。
 */
public final class ShareActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            String uriStr = getIntent() == null ? null : getIntent().getStringExtra("image_uri");
            String caption = getIntent() == null ? null : getIntent().getStringExtra("caption");
            if (uriStr == null || uriStr.isEmpty()) {
                finish();
                return;
            }
            Uri uri = Uri.parse(uriStr);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("image/png");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            if (caption != null && !caption.isEmpty()) {
                send.putExtra(Intent.EXTRA_TEXT, caption);
            }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setPackage("com.tencent.mm");
            try {
                startActivity(send);
            } catch (Throwable t) {
                // 直接拉起微信失败时退回系统分享选择器
                Intent chooser = Intent.createChooser(send, "发送总结图片到微信");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(chooser);
            }
        } catch (Throwable t) {
            Toast.makeText(this, "发送图片失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
        finish();
    }
}
