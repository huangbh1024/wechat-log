package com.huangbh.wxlog.ui;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.util.Date;
import java.util.Locale;

/**
 * 「群聊日报」漫画杂志版长图渲染器（Android Canvas 原生实现）。
 *
 * 版式对齐 skills/wx-group-daily/assets/template.html：
 * 1080px 宽、暖白纸色、朱红强调、宋体标题 + 44px 正文，竖向单栏、留白、一处重点报道。
 * 不依赖 Node/Chrome，直接在微信进程内出图。无插画版（模板的 sheet / cover / art 缺省时同样成立）。
 */
public final class DailyImageRenderer {
    private DailyImageRenderer() {}

    private static final int W = 1080;
    private static final int PAD = 64;
    private static final int CW = W - PAD * 2;

    private static final int INK = 0xFF211F1B;
    private static final int RED = 0xFFCB4218;
    private static final int QUOTE_RED = 0xFFAC3615;
    private static final int LINE = 0xFFB8AE9D;
    private static final int PAPER = 0xFFFFFAF0;
    private static final int FEATURE_BG = 0xFFF8E9D2;
    private static final int PRICE_BG = 0xFFF7EDD8;
    private static final int PRICE_LINE = 0xFFCDBFA9;
    private static final int FOOTER_BG = 0xFF25231F;
    private static final int FOOTER_ACCENT = 0xFFFFAD65;
    private static final int HIGHLIGHT = 0xFFFFCC7F;

    private static final String SERIF = "serif";
    private static final String SANS = "sans-serif";

    private static final String[] DOW_EN = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};
    private static final String[] DOW_CN = {"日", "一", "二", "三", "四", "五", "六"};

    /**
     * 渲染整张长图。先在 1x1 画布上跑一遍得到总高度，再在正式 Bitmap 上绘制。
     */
    public static Bitmap render(JSONObject issue) {
        Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        int totalHeight = draw(new Canvas(probe), issue);
        probe.recycle();

        Bitmap out = Bitmap.createBitmap(W, Math.max(totalHeight, 480), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        draw(canvas, issue);
        return out;
    }

    // ---------------------------------------------------------------------
    // 总装
    // ---------------------------------------------------------------------

    private static int draw(Canvas c, JSONObject d) {
        if (c != null) {
            c.drawColor(PAPER);
        }
        String group = d.optString("group", "");
        String date = d.optString("date", "");
        boolean isGroup = d.optBoolean("isGroup", true);

        int dow = 0;
        String dateDots = date;
        String mmdd = "";
        try {
            LocalDate ld = LocalDate.parse(date);
            dow = ld.getDayOfWeek().getValue() % 7;
            dateDots = date.replace('-', '.');
            mmdd = date.substring(5).replace('-', '/');
        } catch (Throwable ignored) {
        }

        // ================= header =================
        int y = 48;
        int hdrLine = Math.round(36 * 1.63f);
        TextPaint gp = paint(36, INK, true, false, SANS);
        text(c, group, gp, PAD, y - gp.getFontMetricsInt().ascent);

        TextPaint dp = spaced(paint(32, INK, true, false, SANS), 1f);
        float dw = dp.measureText(dateDots);
        TextPaint wp = spaced(paint(26, Color.WHITE, true, false, SANS), 3f);
        float badgeW = wp.measureText(DOW_EN[dow]) + 22f;
        int badgeH = 40;
        int badgeTop = y + (hdrLine - badgeH) / 2;
        float rightEdge = W - PAD;
        rect(c, rightEdge - badgeW, badgeTop, rightEdge, badgeTop + badgeH, fill(RED));
        text(c, DOW_EN[dow], wp, rightEdge - badgeW + 11f,
                centerBaseline(wp, badgeTop + badgeH / 2f));
        text(c, dateDots, dp, rightEdge - badgeW - 10f - dw, y - gp.getFontMetricsInt().ascent);
        y += hdrLine + 16;
        rect(c, PAD, y, W - PAD, y + 6, fill(INK));
        y += 6;

        // ================= 刊头标题 =================
        y += 2;
        TextPaint h1p = spaced(paint(174, INK, true, false, SERIF), -8f);
        String h1Text = isGroup ? "群聊日报" : "聊天日报";
        StaticLayout h1 = lay(h1Text, h1p, CW, Layout.Alignment.ALIGN_NORMAL, 174 * 1.22f);
        drawLayout(c, h1, PAD, y);
        int h1h = h1.getHeight();

        int md = 164;
        float mcx = W - PAD - md / 2f;
        float mcy = y + h1h / 2f;
        if (c != null) {
            c.save();
            c.rotate(-10f, mcx, mcy);
            c.drawCircle(mcx, mcy, md / 2f, fill(RED));
            TextPaint cnP = spaced(paint(37, Color.WHITE, true, false, SANS), 3f);
            String cn = "星期" + DOW_CN[dow];
            c.drawText(cn, mcx - cnP.measureText(cn) / 2f, mcy - 2f, cnP);
            TextPaint numP = spaced(paint(52, Color.WHITE, true, true, SERIF), -2f);
            c.drawText(mmdd, mcx - numP.measureText(mmdd) / 2f, mcy + 54f, numP);
            c.restore();
        }
        y += h1h + 10;
        rect(c, PAD, y, W - PAD, y + 2, fill(INK));
        y += 2;

        // ================= 头版导读 =================
        y += 38;
        TextPaint leadP = spaced(paint(60, INK, true, false, SERIF), -2f);
        CharSequence lead = leadText(d.optString("headline", ""), d.optString("accent", ""));
        StaticLayout leadL = lay(lead, leadP, CW, Layout.Alignment.ALIGN_NORMAL, 60 * 1.46f);
        drawLayout(c, leadL, PAD, y);
        y += leadL.getHeight();
        y += 35;

        // ================= 今日速览 =================
        y = bar(c, y, "今日速览", "THE DAILY");
        TextPaint bodyP = paint(44, INK, false, false, SANS);
        JSONArray intro = d.optJSONArray("intro");
        boolean firstPara = true;
        for (int i = 0; intro != null && i < intro.length(); i++) {
            String s = trim(intro.optString(i, ""));
            if (s.isEmpty()) {
                continue;
            }
            if (!firstPara) {
                y += 20;
            }
            firstPara = false;
            StaticLayout l = lay(rich(s), bodyP, CW, Layout.Alignment.ALIGN_NORMAL, 44 * 1.63f);
            drawLayout(c, l, PAD, y);
            y += l.getHeight();
        }

        // ================= 今日热点 =================
        y += 48;
        JSONArray topics = d.optJSONArray("topics");
        int topicCount = topics == null ? 0 : topics.length();
        String side = "01";
        if (topicCount > 1) {
            side = "01 — " + two(topicCount);
        }
        y = bar(c, y, "今日热点", side);

        for (int i = 0; i < topicCount; i++) {
            JSONObject t = topics.optJSONObject(i);
            if (t == null) {
                continue;
            }
            boolean feature = t.optBoolean("feature", false);
            boolean nextFeature = false;
            if (i + 1 < topicCount) {
                JSONObject n = topics.optJSONObject(i + 1);
                nextFeature = n != null && n.optBoolean("feature", false);
            }
            int startY = y;
            // 先量这一段的高度（不画），feature 需要先铺底色再画内容
            int endY = section(null, y, t, i, i == 0, i == topicCount - 1, nextFeature);
            if (feature) {
                rect(c, 0, startY, W, endY, fill(FEATURE_BG));
            }
            endY = section(c, y, t, i, i == 0, i == topicCount - 1, nextFeature);
            y = endY;
        }

        // ================= 今日总结 =================
        y = bar(c, y, "今日总结", "AFTER HOURS");
        JSONArray summary = d.optJSONArray("summary");
        firstPara = true;
        for (int i = 0; summary != null && i < summary.length(); i++) {
            String s = trim(summary.optString(i, ""));
            if (s.isEmpty()) {
                continue;
            }
            if (!firstPara) {
                y += 20;
            }
            firstPara = false;
            StaticLayout l = lay(rich(s), bodyP, CW, Layout.Alignment.ALIGN_NORMAL, 44 * 1.63f);
            drawLayout(c, l, PAD, y);
            y += l.getHeight();
        }

        // ================= 结尾两行 =================
        String closing = trim(d.optString("closing", ""));
        String highlight = trim(d.optString("highlight", ""));
        if (!closing.isEmpty() || !highlight.isEmpty()) {
            y += 35;
            TextPaint lastP = paint(55, INK, true, false, SERIF);
            SpannableStringBuilder sb = new SpannableStringBuilder();
            if (!closing.isEmpty()) {
                sb.append(rich(closing));
            }
            if (!highlight.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(rich(highlight));
            }
            StaticLayout ll = lay(sb, lastP, CW, Layout.Alignment.ALIGN_CENTER, 55 * 1.45f);
            if (c != null) {
                int line = ll.getLineCount() - 1;
                int lineTop = ll.getLineTop(line);
                int lineBottom = ll.getLineBottom(line);
                float left = ll.getLineLeft(line);
                float right = ll.getLineRight(line);
                float hlTop = lineTop + (lineBottom - lineTop) * 0.66f;
                c.drawRect(PAD + left, y + hlTop, PAD + right, y + lineBottom, fill(HIGHLIGHT));
            }
            drawLayout(c, ll, PAD, y);
            y += ll.getHeight() + 50;
        }

        // ================= footer =================
        TextPaint fp = spaced(paint(32, FOOTER_ACCENT, true, false, SANS), 6f);
        String spirit = "✳　今日群聊精神　✳";
        int spiritH = Math.round(32 * 1.63f);
        TextPaint mp = spaced(paint(49, PAPER, true, false, SERIF), -1f);
        String motto = trim(d.optString("motto", ""));
        StaticLayout ml = lay(rich(motto.isEmpty() ? " " : motto), mp, CW,
                Layout.Alignment.ALIGN_CENTER, 49 * 1.48f);
        int footTop = y;
        int footH = 46 + spiritH + 18 + ml.getHeight() + 50;
        rect(c, 0, footTop, W, footTop + footH, fill(FOOTER_BG));
        if (c != null) {
            float sw = fp.measureText(spirit);
            if (sw > CW) {
                sw = CW;
            }
            c.drawText(spirit, PAD + (CW - sw) / 2f,
                    centerBaseline(fp, footTop + 46 + spiritH / 2f), fp);
        }
        drawLayout(c, ml, PAD, footTop + 46 + spiritH + 18);

        return footTop + footH;
    }

    // ---------------------------------------------------------------------
    // 分节
    // ---------------------------------------------------------------------

    private static int section(Canvas c, int y, JSONObject t, int index, boolean isFirst,
                               boolean isLast, boolean nextIsFeature) {
        boolean feature = t.optBoolean("feature", false);
        y += feature ? 52 : (isFirst ? 16 : 54);

        TextPaint numP = spaced(paint(66, RED, true, true, SERIF), -3f);
        String num = two(index + 1);
        float numW = numP.measureText(num);
        TextPaint h2p = spaced(paint(64, INK, true, false, SERIF), -1.6f);
        StaticLayout h2 = lay(rich(t.optString("title", "")), h2p,
                CW - Math.round(numW) - 20, Layout.Alignment.ALIGN_NORMAL, 64 * 1.3f);
        int rowH = Math.max(h2.getHeight(), Math.round(66 * 1.3f));
        if (c != null) {
            c.drawText(num, PAD, centerBaseline(numP, y + rowH / 2f), numP);
        }
        drawLayout(c, h2, PAD + Math.round(numW) + 20, y);
        y += rowH + 25;

        JSONArray blocks = t.optJSONArray("blocks");
        for (int i = 0; blocks != null && i < blocks.length(); i++) {
            y = block(c, y, blocks.opt(i), feature, i > 0);
        }

        y += feature ? 52 : 54;
        if (!isLast && !nextIsFeature) {
            rect(c, PAD, y, W - PAD, y + 2, fill(LINE));
            y += 2;
        }
        return y;
    }

    private static int block(Canvas c, int y, Object o, boolean feature, boolean notFirst) {
        if (o == null || o == JSONObject.NULL) {
            return y;
        }
        if (o instanceof String) {
            return paragraph(c, y, (String) o, notFirst);
        }
        if (!(o instanceof JSONObject)) {
            return y;
        }
        JSONObject b = (JSONObject) o;

        if (b.has("quote")) {
            return quote(c, y, b, feature, notFirst);
        }
        if (b.has("list")) {
            return list(c, y, b.optJSONArray("list"), notFirst);
        }
        if (b.has("prices")) {
            return prices(c, y, b.optJSONArray("prices"), notFirst);
        }
        String text = trim(b.optString("text", ""));
        if (!text.isEmpty()) {
            return paragraph(c, y, text, notFirst);
        }
        return y;
    }

    private static int paragraph(Canvas c, int y, String text, boolean notFirst) {
        String s = trim(text);
        if (s.isEmpty()) {
            return y;
        }
        if (notFirst) {
            y += 20;
        }
        StaticLayout l = lay(rich(s), paint(44, INK, false, false, SANS), CW,
                Layout.Alignment.ALIGN_NORMAL, 44 * 1.63f);
        drawLayout(c, l, PAD, y);
        return y + l.getHeight();
    }

    private static int quote(Canvas c, int y, JSONObject b, boolean feature, boolean notFirst) {
        String by = trim(b.optString("by", ""));
        String quote = b.optString("quote", "");
        if (feature) {
            int boxL = PAD;
            int boxR = W - PAD - 7;
            int padX = 35;
            int padY = 26;
            int stroke = 3;
            int innerW = boxR - boxL - padX * 2 - stroke * 2;
            TextPaint qp = spaced(paint(50, INK, true, false, SERIF), -1f);
            CharSequence text = quoteText(by, quote, RED);
            StaticLayout l = lay(text, qp, innerW, Layout.Alignment.ALIGN_NORMAL, 50 * 1.4f);
            int boxH = padY * 2 + stroke * 2 + l.getHeight();
            if (notFirst) {
                y += 36;
            }
            if (c != null) {
                c.drawRoundRect(new RectF(boxL + 8, y + 9, boxR + 8, y + boxH + 9), 48, 48, fill(INK));
                c.drawRoundRect(new RectF(boxL, y, boxR, y + boxH), 48, 48, fill(PAPER));
                c.drawRoundRect(new RectF(boxL, y, boxR, y + boxH), 48, 48, strokePaint(INK, stroke));
                // 气泡小尖角
                float tx = boxL + 84 + 14;
                float ty = y - 18 + 14;
                Path diamond = new Path();
                diamond.moveTo(tx, ty - 14);
                diamond.lineTo(tx + 14, ty);
                diamond.lineTo(tx, ty + 14);
                diamond.lineTo(tx - 14, ty);
                diamond.close();
                c.drawPath(diamond, fill(PAPER));
                Path top = new Path();
                top.moveTo(tx - 14, ty);
                top.lineTo(tx, ty - 14);
                top.lineTo(tx + 14, ty);
                c.drawPath(top, strokePaint(INK, stroke));
            }
            drawLayout(c, l, boxL + stroke + padX, y + stroke + padY);
            return y + boxH + 10;
        }
        if (notFirst) {
            y += 28;
        }
        TextPaint qp = spaced(paint(50, QUOTE_RED, true, false, SERIF), -1f);
        StaticLayout l = lay(quoteText(by, quote, INK), qp, CW,
                Layout.Alignment.ALIGN_NORMAL, 50 * 1.4f);
        drawLayout(c, l, PAD, y);
        return y + l.getHeight();
    }

    private static int list(Canvas c, int y, JSONArray items, boolean notFirst) {
        if (items == null || items.length() == 0) {
            return y;
        }
        TextPaint lp = paint(44, INK, false, false, SANS);
        TextPaint bp = paint(42, RED, false, false, SANS);
        boolean first = true;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) {
                continue;
            }
            String name = trim(it.optString("name", ""));
            String text = trim(it.optString("text", ""));
            if (name.isEmpty() && text.isEmpty()) {
                continue;
            }
            if (!first) {
                y += 18;
            }
            first = false;
            SpannableStringBuilder sb = new SpannableStringBuilder();
            if (!name.isEmpty()) {
                int st = sb.length();
                sb.append(name);
                sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(), spanFlag());
                sb.append("  ");
            }
            sb.append(rich(text));
            StaticLayout l = lay(sb, lp, CW - 52, Layout.Alignment.ALIGN_NORMAL, 44 * 1.63f);
            if (c != null) {
                c.drawText("✳", PAD, y + 10 - bp.getFontMetricsInt().ascent, bp);
            }
            drawLayout(c, l, PAD + 52, y);
            y += l.getHeight();
        }
        return y;
    }

    private static int prices(Canvas c, int y, JSONArray items, boolean notFirst) {
        if (items == null || items.length() == 0) {
            return y;
        }
        int n = items.length();
        if (notFirst) {
            y += 27;
        }
        int labelH = Math.round(36 * 1.63f);
        int valueH = Math.round(78 * 1.3f);
        int boxH = 23 + labelH + valueH + 30;
        rect(c, PAD, y, W - PAD, y + boxH, fill(PRICE_BG));

        float colW = CW / (float) n;
        for (int i = 0; i < n; i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) {
                continue;
            }
            boolean hi = it.optBoolean("highlight", false);
            int color = hi ? RED : INK;
            String label = trim(it.optString("label", ""));
            String value = trim(it.optString("value", ""));
            float cx = PAD + colW * (i + 0.5f);

            TextPaint labP = paint(36, color, false, false, SANS);
            text(c, label, labP, cx - labP.measureText(label) / 2f,
                    centerBaseline(labP, y + 23 + labelH / 2f));

            TextPaint yenP = paint(42, color, true, false, SANS);
            TextPaint valP = spaced(paint(78, color, true, false, SERIF), -2f);
            String yen = "¥";
            float yw = yenP.measureText(yen);
            float vw = valP.measureText(value);
            float startX = cx - (yw + 7 + vw) / 2f;
            float vb = centerBaseline(valP, y + 23 + labelH + valueH / 2f);
            text(c, yen, yenP, startX, vb);
            text(c, value, valP, startX + yw + 7, vb);

            if (i > 0) {
                float x = PAD + colW * i;
                rect(c, x, y + 10, x + 2, y + boxH - 10, fill(PRICE_LINE));
            }
        }
        return y + boxH + 27;
    }

    private static int bar(Canvas c, int y, String title, String side) {
        rect(c, PAD, y, W - PAD, y + 5, fill(INK));
        y += 5 + 15;
        TextPaint tp = spaced(paint(35, INK, true, false, SANS), 4f);
        TextPaint sp = spaced(paint(24, RED, true, false, SANS), 3f);
        float baseline = y - tp.getFontMetricsInt().ascent;
        text(c, title, tp, PAD, baseline);
        text(c, side, sp, W - PAD - sp.measureText(side), baseline);
        y += Math.round(35 * 1.63f);
        y += 18;
        return y;
    }

    // ---------------------------------------------------------------------
    // 文本
    // ---------------------------------------------------------------------

    private static int spanFlag() {
        return Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
    }

    private static CharSequence leadText(String headline, String accent) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(rich(headline));
        if (!accent.isEmpty()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            int st = sb.length();
            sb.append(rich(accent));
            sb.setSpan(new ForegroundColorSpan(RED), st, sb.length(), spanFlag());
        }
        return sb;
    }

    private static CharSequence quoteText(String by, String quote, int citeColor) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (!by.isEmpty()) {
            int st = sb.length();
            sb.append(by);
            sb.setSpan(new AbsoluteSizeSpan(36), st, sb.length(), spanFlag());
            sb.setSpan(new ForegroundColorSpan(citeColor), st, sb.length(), spanFlag());
            sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(), spanFlag());
            sb.setSpan(new TypefaceSpan(SANS), st, sb.length(), spanFlag());
            sb.append("  ");
        }
        sb.append(rich("「" + quote + "」"));
        return sb;
    }

    /**
     * 模板支持的轻量标记：**加粗**、[[短语不换行]]、\n 换行。其余按纯文本处理。
     */
    private static CharSequence rich(String s) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (s == null || s.isEmpty()) {
            return sb;
        }
        StringBuilder buf = new StringBuilder();
        boolean bold = false;
        int i = 0;
        int n = s.length();
        while (i < n) {
            char ch = s.charAt(i);
            if (ch == '*' && i + 1 < n && s.charAt(i + 1) == '*') {
                if (buf.length() > 0) {
                    int st = sb.length();
                    sb.append(buf);
                    buf.setLength(0);
                    if (bold) {
                        sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(), spanFlag());
                    }
                }
                bold = !bold;
                i += 2;
                continue;
            }
            if (ch == '[' && i + 1 < n && s.charAt(i + 1) == '[') {
                i += 2;
                continue;
            }
            if (ch == ']' && i + 1 < n && s.charAt(i + 1) == ']') {
                i += 2;
                continue;
            }
            buf.append(ch == '\r' ? '\n' : ch);
            i++;
        }
        if (buf.length() > 0) {
            int st = sb.length();
            sb.append(buf);
            if (bold) {
                sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(), spanFlag());
            }
        }
        return sb;
    }

    private static TextPaint paint(int px, int color, boolean bold, boolean italic, String family) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setTextSize(px);
        int style = (bold ? Typeface.BOLD : 0) | (italic ? Typeface.ITALIC : 0);
        p.setTypeface(Typeface.create(family, style));
        return p;
    }

    private static TextPaint spaced(TextPaint p, float letterSpacingPx) {
        if (letterSpacingPx != 0f) {
            p.setLetterSpacing(letterSpacingPx / p.getTextSize());
        }
        return p;
    }

    private static StaticLayout lay(CharSequence text, TextPaint p, int width,
                                    Layout.Alignment align, float lineHeightPx) {
        Paint.FontMetricsInt fm = p.getFontMetricsInt();
        float add = lineHeightPx - (fm.descent - fm.ascent);
        return StaticLayout.Builder.obtain(text, 0, text.length(), p, Math.max(1, width))
                .setAlignment(align)
                .setIncludePad(false)
                .setLineSpacing(add, 1f)
                .build();
    }

    private static void drawLayout(Canvas c, StaticLayout l, float x, float y) {
        if (c == null) {
            return;
        }
        c.save();
        c.translate(x, y);
        l.draw(c);
        c.restore();
    }

    private static void text(Canvas c, String s, TextPaint p, float x, float baseline) {
        if (c == null || s == null || s.isEmpty()) {
            return;
        }
        c.drawText(s, x, baseline, p);
    }

    private static float centerBaseline(TextPaint p, float cy) {
        Paint.FontMetrics fm = p.getFontMetrics();
        return cy - (fm.ascent + fm.descent) / 2f;
    }

    private static void rect(Canvas c, float l, float t, float r, float b, Paint p) {
        if (c != null && r > l && b > t) {
            c.drawRect(l, t, r, b, p);
        }
    }

    private static Paint fill(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);
        return p;
    }

    private static Paint strokePaint(int color, float width) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(width);
        return p;
    }

    private static String two(int n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    // ---------------------------------------------------------------------
    // 保存 PNG
    // ---------------------------------------------------------------------

    /** 保存结果：可读位置说明 + 相册 content:// URI + 可用于发送的本地文件路径 */
    public static final class SavedImage {
        public final String display;
        public final Uri uri;
        public final String filePath;

        SavedImage(String display, Uri uri, String filePath) {
            this.display = display;
            this.uri = uri;
            this.filePath = filePath;
        }
    }

    public static SavedImage savePng(Context context, Bitmap bitmap) throws Exception {
        String name = "wxlog_daily_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".png";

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

        String display = file.getAbsolutePath();
        Uri uri = null;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/WxLog");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri ins = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (ins != null) {
                try (OutputStream os = cr.openOutputStream(ins)) {
                    if (os == null) {
                        throw new Exception("无法写入相册文件");
                    }
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                        throw new Exception("PNG 编码失败");
                    }
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                cr.update(ins, done, null, null);
                uri = ins;
                display = "Pictures/WxLog/" + name;
            }
        }
        return new SavedImage(display, uri, file.getAbsolutePath());
    }
}
