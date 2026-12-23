package com.huangbh.wxlog;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * 把生成的日报图片直接发到当前会话。
 *
 * 走微信自己的 SendImgProxyUI（「相册选图 → 发送」用的同一个内部入口）：
 *   GalleryUI_ToUser                             目标会话 username（xxx@chatroom / wxid_xxx / filehelper）
 *   CropImage_OutputPath_List (ArrayList<String>)  要发送的图片文件路径列表
 *
 * 由微信自己完成压缩、落库、上传，不 hook 任何发送接口，也不改微信原有逻辑。
 * 这些 extra 名字来自微信 8.0.79 的 SendImgProxyUI 字节码，升级后若失效会退回到系统分享面板。
 */
final class WeChatSender {
    private WeChatSender() {}

    private static final String SEND_IMG_UI = "com.tencent.mm.ui.chatting.SendImgProxyUI";
    private static final String KEY_MULTI_PIC = "key_select_multi_pic_item";
    private static final String MEDIA_ITEM_CLS =
            "com.tencent.mm.plugin.gallery.model.GalleryItem$MediaItem";

    /**
     * 主动发送文本消息的反射入口（微信内部「聊天页发送文字」用的同一条链路）：
     *   R1.a(talker) -> Q1  ->  talker / content / type=1  ->  b()
     * 4 个列依次是：工厂类 / 请求类 / 设置 talker 的方法 / 设置 content 的方法 /
     * 设置 type 的方法 / 执行发送的方法。
     */
    private static final String[][] TEXT_SEND_TARGETS = new String[][]{
            {"f61.t1", "f61.s1", "h", "e", "i", "b"},   // 微信 8.0.79
            {"u01.r1", "u01.q1", "g", "e", "h", "b"},   // 微信 8.0.72
            {"hz0.r1", "hz0.q1", "g", "e", "h", "b"},   // 微信 8.0.70
            {"px0.r1", "px0.q1", "g", "e", "h", "b"},   // 微信 8.0.68
    };

    /**
     * 构造一张「图片」类型的 GalleryItem$MediaItem（相册选图后微信传的就是这个东西）。
     * SendImgProxyUI 的发送队列只从 key_select_multi_pic_item 里取，光给路径列表会被静默跳过。
     * 工厂方法签名（8.0.79）：c(int type, long id, String path, String thumb, String extra)
     * type：1=图片，6=实况照片，其它=视频。这里只发普通图片。
     */
    private static Parcelable newMediaItem(String path) throws Exception {
        Context ctx = ChatHook.appContext();
        ClassLoader cl = ctx != null ? ctx.getClassLoader() : null;
        if (cl == null) {
            cl = WeChatSender.class.getClassLoader();
        }
        Class<?> mi = Class.forName(MEDIA_ITEM_CLS, false, cl);
        Method factory = mi.getDeclaredMethod("c",
                int.class, long.class, String.class, String.class, String.class);
        factory.setAccessible(true);
        Object o = factory.invoke(null, 1, System.currentTimeMillis(), path, "", "");
        if (!(o instanceof Parcelable)) {
            throw new Exception("MediaItem 工厂返回了意外类型");
        }
        return (Parcelable) o;
    }

    private static Intent sendIntent(String talker, String filePath) throws Exception {
        if (talker == null || talker.isEmpty()) {
            throw new Exception("找不到发送目标会话");
        }
        if (filePath == null || filePath.isEmpty()) {
            throw new Exception("找不到要发送的图片文件");
        }
        Intent it = new Intent();
        it.setClassName(Config.WECHAT_PACKAGE, SEND_IMG_UI);
        it.putExtra("GalleryUI_ToUser", talker);
        ArrayList<String> paths = new ArrayList<>();
        paths.add(filePath);
        it.putStringArrayListExtra("CropImage_OutputPath_List", paths);

        ArrayList<Parcelable> items = new ArrayList<>();
        items.add(newMediaItem(filePath));
        it.putParcelableArrayListExtra(KEY_MULTI_PIC, items);

        // 走「相册选图」的默认参数：压缩发送、来自相册(source=3)
        it.putExtra("CropImage_Compress_Img", true);
        it.putExtra("CropImage_rotateCount", 0);
        it.putExtra("KSelectImgUseTime", SystemClock.elapsedRealtime());
        return it;
    }

    static void sendImage(Activity a, String talker, String filePath) throws Exception {
        if (a == null || a.isFinishing()) {
            throw new Exception("当前界面已关闭");
        }
        SummaryImageStore.markSending(talker);
        a.startActivity(sendIntent(talker, filePath));
    }

    /**
     * 自动发送（@我 + 关键词 触发）：优先用当前前台的微信 Activity 拉起 SendImgProxyUI；
     * 微信在后台（没有前台 Activity）时退回用 Application Context 启动。
     */
    static void sendImageAuto(String talker, String filePath) throws Exception {
        Intent it = sendIntent(talker, filePath);
        SummaryImageStore.markSending(talker);
        Activity a = ChatHook.currentActivity();
        if (a != null) {
            a.startActivity(it);
            return;
        }
        Context ctx = ChatHook.appContext();
        if (ctx == null) {
            throw new Exception("找不到微信上下文");
        }
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(it);
    }

    /**
     * 用微信自己的发送链路给会话发一条文本消息（例如「不是好友，不支持艾特总结」的提示）。
     * 在微信主线程执行；失败只记日志，不影响聊天。
     */
    static void sendText(final String talker, final String text) {
        if (talker == null || talker.isEmpty() || text == null || text.isEmpty()) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    String via = sendTextOnMain(talker, text);
                    ChatHook.log("text message sent: talker=" + talker + " via=" + via);
                } catch (Throwable t) {
                    ChatHook.log("text message send failed: talker=" + talker + " " + t);
                }
            }
        });
    }

    private static String sendTextOnMain(String talker, String text) throws Exception {
        Context ctx = ChatHook.appContext();
        ClassLoader cl = ctx != null ? ctx.getClassLoader() : null;
        if (cl == null) {
            cl = WeChatSender.class.getClassLoader();
        }
        Throwable last = null;
        for (String[] target : TEXT_SEND_TARGETS) {
            try {
                Class<?> factory = Class.forName(target[0], false, cl);
                Class<?> request = Class.forName(target[1], false, cl);
                Method create = factory.getDeclaredMethod("a", String.class);
                if (!request.isAssignableFrom(create.getReturnType())) {
                    continue;
                }
                create.setAccessible(true);
                Object q = create.invoke(null, talker);
                if (q == null) {
                    continue;
                }
                Method setTalker = request.getDeclaredMethod(target[2], String.class);
                Method setContent = request.getDeclaredMethod(target[3], String.class);
                Method setType = request.getDeclaredMethod(target[4], int.class);
                Method exec = request.getDeclaredMethod(target[5]);
                setTalker.setAccessible(true);
                setContent.setAccessible(true);
                setType.setAccessible(true);
                exec.setAccessible(true);
                setTalker.invoke(q, talker);
                setContent.invoke(q, text);
                setType.invoke(q, 1);
                exec.invoke(q);
                return target[0] + " -> " + target[1];
            } catch (ClassNotFoundException | NoSuchMethodException e) {
                last = e;
            } catch (Throwable e) {
                last = e;
                ChatHook.log("text send via " + target[0] + " failed: " + e);
            }
        }
        throw new Exception("找不到可用的文本发送入口"
                + (last == null ? "" : "：" + last));
    }

    /**
     * 兜底：直接调 SendImgProxyUI 失败时，退回系统分享面板让用户自己选聊天。
     * 只用相册的 content:// URI（Android 10+ 才有），避免 file:// 触发 FileUriExposedException。
     */
    static void shareFallback(Activity a, String caption, android.net.Uri uri) {
        if (a == null || uri == null) {
            return;
        }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("image/png");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            if (caption != null && !caption.isEmpty()) {
                send.putExtra(Intent.EXTRA_TEXT, caption);
            }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, "发送日报图片");
            a.startActivity(chooser);
        } catch (Throwable ignored) {
        }
    }
}
