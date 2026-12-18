package com.huangbh.wxlog.ui;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 把 AI 总结 JSON 在本地用 Android Canvas 渲染成一张 1080px 宽的「总结卡片」PNG。
 * 完全离线生成，不调用额外的图片生成 API。
 */
public final class SummaryImageRenderer {
    private SummaryImageRenderer() {}

    private static final int W = 1080;
    private static final int PAD = 64;
    private static final int CARD_PAD_X = 40;
    private static final int CARD_RADIUS = 32;

    private static final int ACCENT = 0xFF2563EB;
    private static final int WARN_ACCENT = 0xFFB45309;
    private static final int WARN_BG = 0xFFFEF3C7;
    private static final int TEXT_PRIMARY = 0xFF111827;
    private static final int TEXT_BODY = 0xFF374151;
    private static final int TEXT_SECONDARY = 0xFF6B7280;
    private static final int TEXT_MUTED = 0xFF9CA3AF;
    private static final int BG = 0xFFF6F3EC;
    private static final int CARD_BG = 0xFFFFFFFF;
    private static final int CARD_BORDER = 0xFFECE8DF;
    private static final int QUOTE_BG = 0xFFF5F3EE;

    /**
     * 渲染总结卡片。先在 1x1 画布上做一次测量得到总高度，再在正式 Bitmap 上绘制。
     */
    public static Bitmap render(JSONObject summary) {
        Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        Canvas probeCanvas = new Canvas(probe);
        int totalHeight = draw(probeCanvas, summary);
        probe.recycle();

        Bitmap out = Bitmap.createBitmap(W, Math.max(totalHeight, 480), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        draw(canvas, summary);
        return out;
    }

    private static int draw(Canvas c, JSONObject s) {
        int contentW = W - PAD * 2;

        // ---------------- Header ----------------
        TextPaint tagP = paint(28, 0xFFBFDBFE, true, false);
        tagP.setLetterSpacing(0.12f);
        TextPaint titleP = paint(64, Color.WHITE, true, false);
        TextPaint subP = paint(32, 0xFFE0E7FF, false, false);
        TextPaint metaP = paint(26, 0xFFBFDBFE, false, false);

        String title = s.optString("title", "聊天总结");
        if (title.isEmpty()) {
            title = "聊天总结";
        }
        String subtitle = s.optString("subtitle", "");
        String meta = buildMeta(s);

        int hy = 88;
        int tagBaseline = hy + 28;
        hy += 44;
        int titleTop = hy + 12;
        int titleH = wrappedHeight(title, titleP, contentW);
        hy = titleTop + titleH;

        int subTop = hy + 12;
        int subH = subtitle.isEmpty() ? 0 : wrappedHeight(subtitle, subP, contentW);
        hy = subTop + subH;

        int metaTop = hy + (subH > 0 ? 14 : 16);
        int metaH = wrappedHeight(meta, metaP, contentW);
        hy = metaTop + metaH;
        int headerBottom = hy + 52;

        c.drawColor(BG);
        Paint headerBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        headerBg.setShader(new LinearGradient(0, 0, W, headerBottom,
                0xFF1E3A8A, 0xFF2563EB, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, headerBottom, headerBg);

        c.drawText("WXLOG · AI 聊天总结", PAD, tagBaseline, tagP);
        drawWrapped(c, title, titleP, PAD, titleTop, contentW);
        if (subH > 0) {
            drawWrapped(c, subtitle, subP, PAD, subTop, contentW);
        }
        drawWrapped(c, meta, metaP, PAD, metaTop, contentW);

        int y = headerBottom + 44;

        // ---------------- Sections ----------------
        String overview = s.optString("overview", "");
        if (!overview.isEmpty()) {
            y = drawTextCard(c, y, "整体概括", overview);
        }
        JSONArray topics = s.optJSONArray("topics");
        if (topics != null && topics.length() > 0) {
            y = drawTopicsCard(c, y, topics);
        }
        JSONArray points = s.optJSONArray("key_points");
        if (points != null && points.length() > 0) {
            y = drawBulletCard(c, y, "关键要点", points, "• ");
        }
        JSONArray quotes = s.optJSONArray("quotes");
        if (quotes != null && quotes.length() > 0) {
            y = drawQuotesCard(c, y, quotes);
        }
        JSONArray revoked = s.optJSONArray("revokedMessages");
        if (revoked != null && revoked.length() > 0) {
            y = drawRevokedCard(c, y, revoked, s.optJSONArray("revoked_notes"));
        }
        JSONArray actions = s.optJSONArray("action_items");
        if (actions != null && actions.length() > 0) {
            y = drawBulletCard(c, y, "待办与约定", actions, "□ ");
        }
        String sentiment = s.optString("sentiment", "");
        if (!sentiment.isEmpty()) {
            y = drawTextCard(c, y, "整体氛围", sentiment);
        }

        // ---------------- Footer ----------------
        TextPaint footP = paint(24, TEXT_MUTED, false, false);
        y += 12;
        String foot = "由 Claude (" + s.optString("model", "claude-opus-5-5")
                + ") 分析生成 · WxLog · " + s.optString("generatedAt", "");
        int footH = wrappedHeight(foot, footP, contentW);
        drawCentered(c, foot, footP, y, contentW);
        y += footH + 56;
        return y;
    }

    private static String buildMeta(JSONObject s) {
        StringBuilder sb = new StringBuilder();
        String chatName = s.optString("chatName", "");
        if (!chatName.isEmpty()) {
            sb.append(chatName).append(" · ");
        }
        sb.append(s.optBoolean("isGroup", false) ? "群聊" : "私聊");
        sb.append(" · ").append(s.optInt("messageCount", 0)).append(" 条消息");
        String range = s.optString("range", "");
        if (!range.isEmpty()) {
            sb.append(" · ").append(range);
        }
        JSONArray revoked = s.optJSONArray("revokedMessages");
        if (revoked != null && revoked.length() > 0) {
            sb.append(" · 含 ").append(revoked.length()).append(" 条已撤回留痕");
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------------
    // Card renderers
    // ---------------------------------------------------------------------

    private static int drawTextCard(Canvas c, int top, String title, String body) {
        int innerX = PAD + CARD_PAD_X;
        int innerW = W - PAD * 2 - CARD_PAD_X * 2;
        TextPaint bodyP = paint(31, TEXT_BODY, false, false);
        int bodyH = wrappedHeight(body, bodyP, innerW);
        int cardH = 36 + 44 + 20 + bodyH + 40;
        drawCardBg(c, top, cardH);
        int cy = drawSectionTitle(c, title, innerX, top + 36) + 20;
        drawWrapped(c, body, bodyP, innerX, cy, innerW);
        return top + cardH + 28;
    }

    private static int drawTopicsCard(Canvas c, int top, JSONArray topics) {
        int innerX = PAD + CARD_PAD_X;
        int innerW = W - PAD * 2 - CARD_PAD_X * 2;
        TextPaint nameP = paint(31, ACCENT, true, false);
        TextPaint detailP = paint(29, TEXT_SECONDARY, false, false);

        int bodyH = 0;
        for (int i = 0; i < topics.length(); i++) {
            JSONObject t = topics.optJSONObject(i);
            if (t == null) {
                continue;
            }
            String name = t.optString("name", "");
            String detail = t.optString("detail", "");
            bodyH += wrappedHeight(name, nameP, innerW);
            if (!detail.isEmpty()) {
                bodyH += 8 + wrappedHeight(detail, detailP, innerW);
            }
            bodyH += 22;
        }
        if (bodyH == 0) {
            return top;
        }
        int cardH = 36 + 44 + 20 + bodyH + 40;
        drawCardBg(c, top, cardH);
        int cy = drawSectionTitle(c, "主要话题", innerX, top + 36) + 20;
        for (int i = 0; i < topics.length(); i++) {
            JSONObject t = topics.optJSONObject(i);
            if (t == null) {
                continue;
            }
            String name = t.optString("name", "");
            String detail = t.optString("detail", "");
            cy = drawWrapped(c, name, nameP, innerX, cy, innerW);
            if (!detail.isEmpty()) {
                cy += 8;
                cy = drawWrapped(c, detail, detailP, innerX, cy, innerW);
            }
            cy += 22;
        }
        return top + cardH + 28;
    }

    private static int drawBulletCard(Canvas c, int top, String title, JSONArray items, String bullet) {
        int innerX = PAD + CARD_PAD_X;
        int innerW = W - PAD * 2 - CARD_PAD_X * 2;
        TextPaint bodyP = paint(30, TEXT_BODY, false, false);

        int bodyH = 0;
        for (int i = 0; i < items.length(); i++) {
            String line = bullet + items.optString(i, "");
            bodyH += wrappedHeight(line, bodyP, innerW) + 14;
        }
        int cardH = 36 + 44 + 20 + bodyH + 40;
        drawCardBg(c, top, cardH);
        int cy = drawSectionTitle(c, title, innerX, top + 36) + 20;
        for (int i = 0; i < items.length(); i++) {
            String line = bullet + items.optString(i, "");
            cy = drawWrapped(c, line, bodyP, innerX, cy, innerW) + 14;
        }
        return top + cardH + 28;
    }

    private static int drawQuotesCard(Canvas c, int top, JSONArray quotes) {
        int innerX = PAD + CARD_PAD_X;
        int innerW = W - PAD * 2 - CARD_PAD_X * 2;
        int quotePad = 28;
        int quoteInnerW = innerW - quotePad * 2;
        TextPaint quoteP = paint(30, TEXT_PRIMARY, false, true);
        TextPaint byP = paint(26, TEXT_SECONDARY, false, false);
        Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boxPaint.setColor(QUOTE_BG);
        Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        barPaint.setColor(ACCENT);

        int count = quotes.length();
        int[] boxHeights = new int[count];
        int bodyH = 0;
        for (int i = 0; i < count; i++) {
            JSONObject q = quotes.optJSONObject(i);
            if (q == null) {
                continue;
            }
            String text = "“" + q.optString("text", "") + "”";
            String sender = q.optString("sender", "");
            int h = quotePad + wrappedHeight(text, quoteP, quoteInnerW)
                    + (sender.isEmpty() ? 0 : 10 + 34) + quotePad;
            boxHeights[i] = h;
            bodyH += h + 18;
        }
        if (bodyH == 0) {
            return top;
        }
        int cardH = 36 + 44 + 20 + bodyH + 40;
        drawCardBg(c, top, cardH);
        int cy = drawSectionTitle(c, "原话摘录", innerX, top + 36) + 20;
        for (int i = 0; i < count; i++) {
            JSONObject q = quotes.optJSONObject(i);
            if (q == null) {
                continue;
            }
            int h = boxHeights[i];
            RectF box = new RectF(innerX, cy, innerX + innerW, cy + h);
            c.drawRoundRect(box, 20, 20, boxPaint);
            c.drawRoundRect(new RectF(innerX, cy + 14, innerX + 7, cy + h - 14), 4, 4, barPaint);

            int qx = innerX + quotePad;
            int qy = cy + quotePad;
            String text = "“" + q.optString("text", "") + "”";
            qy = drawWrapped(c, text, quoteP, qx, qy, quoteInnerW);
            String sender = q.optString("sender", "");
            if (!sender.isEmpty()) {
                qy += 10;
                c.drawText("— " + sender, qx, qy + 26, byP);
            }
            cy += h + 18;
        }
        return top + cardH + 28;
    }

    private static int drawRevokedCard(Canvas c, int top, JSONArray revoked, JSONArray notes) {
        int innerX = PAD + CARD_PAD_X;
        int innerW = W - PAD * 2 - CARD_PAD_X * 2;
        TextPaint metaP = paint(26, WARN_ACCENT, true, false);
        TextPaint bodyP = paint(30, TEXT_PRIMARY, false, false);
        TextPaint noteP = paint(28, TEXT_BODY, false, false);

        int shown = Math.min(revoked.length(), 6);
        int bodyH = 0;
        for (int i = 0; i < shown; i++) {
            JSONObject r = revoked.optJSONObject(i);
            if (r == null) {
                continue;
            }
            String line = revokedMetaLine(r);
            bodyH += wrappedHeight(line, metaP, innerW) + 8
                    + wrappedHeight(r.optString("content", ""), bodyP, innerW) + 22;
        }
        if (revoked.length() > shown) {
            bodyH += 30 + 16;
        }
        int noteCount = notes == null ? 0 : Math.min(notes.length(), 5);
        if (noteCount > 0) {
            bodyH += wrappedHeight("AI 特别标注：", metaP, innerW) + 10;
            for (int i = 0; i < noteCount; i++) {
                String note = notes.optString(i, "");
                if (!note.isEmpty()) {
                    bodyH += wrappedHeight("· " + note, noteP, innerW) + 10;
                }
            }
            bodyH += 12;
        }
        if (bodyH == 0) {
            return top;
        }
        int cardH = 36 + 44 + 20 + bodyH + 40;
        drawCardBg(c, top, cardH);
        int cy = drawSectionTitleColored(c, "已撤回消息（留痕）", innerX, top + 36, WARN_ACCENT) + 20;
        for (int i = 0; i < shown; i++) {
            JSONObject r = revoked.optJSONObject(i);
            if (r == null) {
                continue;
            }
            cy = drawWrapped(c, revokedMetaLine(r), metaP, innerX, cy, innerW) + 8;
            cy = drawWrapped(c, r.optString("content", ""), bodyP, innerX, cy, innerW) + 22;
        }
        if (revoked.length() > shown) {
            String more = "…另有 " + (revoked.length() - shown) + " 条已撤回留痕未在图片中展示";
            cy = drawWrapped(c, more, noteP, innerX, cy, innerW) + 16;
        }
        if (noteCount > 0) {
            cy = drawWrapped(c, "AI 特别标注：", metaP, innerX, cy, innerW) + 10;
            for (int i = 0; i < noteCount; i++) {
                String note = notes.optString(i, "");
                if (!note.isEmpty()) {
                    cy = drawWrapped(c, "· " + note, noteP, innerX, cy, innerW) + 10;
                }
            }
        }
        return top + cardH + 28;
    }

    private static String revokedMetaLine(JSONObject r) {
        StringBuilder sb = new StringBuilder("[已撤回] ");
        String time = r.optString("time", "");
        String sender = r.optString("senderName", r.optString("sender", ""));
        if (!time.isEmpty()) {
            sb.append(time).append(" · ");
        }
        if (!sender.isEmpty()) {
            sb.append(sender);
        }
        return sb.toString();
    }

    private static int drawSectionTitleColored(Canvas c, String title, int x, int y, int color) {
        Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        bar.setColor(color);
        c.drawRoundRect(new RectF(x, y + 4, x + 8, y + 36), 4, 4, bar);
        TextPaint tp = paint(34, TEXT_PRIMARY, true, false);
        c.drawText(title, x + 24, y + 33, tp);
        return y + 44;
    }

    private static void drawCardBg(Canvas c, int top, int height) {
        RectF r = new RectF(PAD, top, W - PAD, top + height);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(CARD_BG);
        c.drawRoundRect(r, CARD_RADIUS, CARD_RADIUS, fill);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2f);
        stroke.setColor(CARD_BORDER);
        c.drawRoundRect(r, CARD_RADIUS, CARD_RADIUS, stroke);
    }

    private static int drawSectionTitle(Canvas c, String title, int x, int y) {
        Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        bar.setColor(ACCENT);
        c.drawRoundRect(new RectF(x, y + 4, x + 8, y + 36), 4, 4, bar);
        TextPaint tp = paint(34, TEXT_PRIMARY, true, false);
        c.drawText(title, x + 24, y + 33, tp);
        return y + 44;
    }

    // ---------------------------------------------------------------------
    // Text helpers
    // ---------------------------------------------------------------------

    private static TextPaint paint(int px, int color, boolean bold, boolean italic) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setTextSize(px);
        int style = (bold ? Typeface.BOLD : 0) | (italic ? Typeface.ITALIC : 0);
        p.setTypeface(Typeface.create("sans-serif", style));
        return p;
    }

    private static StaticLayout layout(String text, TextPaint p, int width, Layout.Alignment align) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), p, Math.max(1, width))
                .setAlignment(align)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.22f)
                .build();
    }

    private static int wrappedHeight(String text, TextPaint p, int width) {
        if (TextUtils.isEmpty(text)) {
            return 0;
        }
        return layout(text, p, width, Layout.Alignment.ALIGN_NORMAL).getHeight();
    }

    private static int drawWrapped(Canvas c, String text, TextPaint p, int x, int y, int width) {
        if (TextUtils.isEmpty(text)) {
            return y;
        }
        StaticLayout sl = layout(text, p, width, Layout.Alignment.ALIGN_NORMAL);
        c.save();
        c.translate(x, y);
        sl.draw(c);
        c.restore();
        return y + sl.getHeight();
    }

    private static void drawCentered(Canvas c, String text, TextPaint p, int y, int width) {
        StaticLayout sl = layout(text, p, width, Layout.Alignment.ALIGN_CENTER);
        c.save();
        c.translate(PAD, y);
        sl.draw(c);
        c.restore();
    }

    // ---------------------------------------------------------------------
    // Save PNG
    // ---------------------------------------------------------------------

    /** 保存结果：可读位置说明 + 可用于分享的 content:// URI */
    public static final class SavedImage {
        public final String display;
        public final Uri uri;

        SavedImage(String display, Uri uri) {
            this.display = display;
            this.uri = uri;
        }
    }

    public static String savePng(Context context, Bitmap bitmap) throws Exception {
        return savePngEx(context, bitmap).display;
    }

    /**
     * 保存 PNG。Android 10+ 写入系统相册 Pictures/WxLog（无需存储权限）；
     * Android 8/9 写入 APP 外部私有目录并通过 FileProvider 暴露分享 URI。
     */
    public static SavedImage savePngEx(Context context, Bitmap bitmap) throws Exception {
        String name = "wxlog_summary_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".png";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/WxLog");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new Exception("无法在相册中创建文件");
            }
            try (OutputStream os = cr.openOutputStream(uri)) {
                if (os == null) {
                    throw new Exception("无法写入相册文件");
                }
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                    throw new Exception("PNG 编码失败");
                }
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return new SavedImage("Pictures/WxLog/" + name, uri);
        } else {
            File base = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (base == null) {
                base = context.getFilesDir();
            }
            File dir = new File(base, "WxLog");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new Exception("无法创建目录: " + dir);
            }
            File file = new File(dir, name);
            try (FileOutputStream os = new FileOutputStream(file)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                    throw new Exception("PNG 编码失败");
                }
            }
            Uri uri = androidx.core.content.FileProvider.getUriForFile(
                    context, context.getPackageName() + ".files", file);
            return new SavedImage(file.getAbsolutePath(), uri);
        }
    }
}
