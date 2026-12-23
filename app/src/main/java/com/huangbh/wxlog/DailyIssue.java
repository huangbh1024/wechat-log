package com.huangbh.wxlog;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * wx-group-daily 稿件（daily.json）的解析与规范化。
 *
 * 结构来自 skills/wx-group-daily/references/layout.md + example.json：
 *   group / date / headline / accent / intro / topics(blocks) / summary / closing / highlight / motto
 *
 * AI 返回的 JSON 不可信，这里逐字段裁剪、丢垃圾，保证渲染器拿到的都是干净数据。
 */
final class DailyIssue {
    private DailyIssue() {}

    private static final int MAX_TOPICS = 5;

    static JSONObject parse(String raw, String group, String date, boolean isGroup) throws Exception {
        if (raw == null || raw.trim().isEmpty()) {
            throw new Exception("AI 返回内容为空");
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new Exception("AI 返回内容不是 JSON: " + clip(raw.trim(), 120));
        }
        JSONObject src;
        try {
            src = new JSONObject(raw.substring(start, end + 1));
        } catch (Throwable t) {
            throw new Exception("AI 返回 JSON 解析失败: " + t.getMessage());
        }

        JSONArray topics = topics(src.optJSONArray("topics"));
        if (topics.length() == 0) {
            throw new Exception("AI 返回的日报缺少 topics（话题）内容");
        }

        JSONObject out = new JSONObject();
        out.put("group", group == null ? "" : group);
        out.put("date", date == null ? "" : date);
        out.put("isGroup", isGroup);

        String headline = clean(src.optString("headline", ""));
        if (headline.isEmpty()) {
            headline = clean(src.optString("title", ""));
        }
        if (headline.isEmpty()) {
            headline = topics.optJSONObject(0).optString("title", "今日群聊日报");
        }
        out.put("headline", clip(headline, 80));
        out.put("accent", clip(clean(src.optString("accent", "")), 80));
        out.put("intro", paragraphs(src.optJSONArray("intro"), 4, 240));
        out.put("topics", topics);
        out.put("summary", paragraphs(src.optJSONArray("summary"), 4, 240));
        out.put("closing", clip(clean(src.optString("closing", "")), 60));
        out.put("highlight", clip(clean(src.optString("highlight", "")), 60));
        out.put("motto", clip(clean(src.optString("motto", "")), 80));
        return out;
    }

    private static JSONArray topics(JSONArray src) throws Exception {
        JSONArray out = new JSONArray();
        if (src == null) {
            return out;
        }
        boolean hasFeature = false;
        for (int i = 0; i < src.length() && out.length() < MAX_TOPICS; i++) {
            Object o = src.opt(i);
            if (!(o instanceof JSONObject)) {
                continue;
            }
            JSONObject t = (JSONObject) o;
            String title = clean(t.optString("title", ""));
            JSONArray blocks = blocks(t.optJSONArray("blocks"));
            if (title.isEmpty() || blocks.length() == 0) {
                continue;
            }
            JSONObject nt = new JSONObject();
            nt.put("title", clip(title, 30));
            boolean feature = t.optBoolean("feature", false);
            if (feature && !hasFeature) {
                nt.put("feature", true);
                hasFeature = true;
            }
            nt.put("blocks", blocks);
            out.put(nt);
        }
        return out;
    }

    private static JSONArray blocks(JSONArray src) throws Exception {
        JSONArray out = new JSONArray();
        if (src == null) {
            return out;
        }
        for (int i = 0; i < src.length(); i++) {
            Object o = src.opt(i);
            if (o == null || o == JSONObject.NULL) {
                continue;
            }
            if (o instanceof String) {
                String s = clean((String) o);
                if (!s.isEmpty()) {
                    out.put(clip(s, 600));
                }
                continue;
            }
            if (!(o instanceof JSONObject)) {
                continue;
            }
            JSONObject b = (JSONObject) o;

            String quote = clean(b.optString("quote", ""));
            if (!quote.isEmpty()) {
                JSONObject q = new JSONObject();
                q.put("by", clip(clean(b.optString("by", "")), 30));
                q.put("quote", clip(quote, 300));
                out.put(q);
                continue;
            }

            JSONArray list = b.optJSONArray("list");
            if (list != null) {
                JSONArray items = new JSONArray();
                for (int j = 0; j < list.length() && items.length() < 8; j++) {
                    Object it = list.opt(j);
                    String name = "";
                    String text = "";
                    if (it instanceof JSONObject) {
                        JSONObject jo = (JSONObject) it;
                        name = clean(jo.optString("name", ""));
                        text = clean(jo.optString("text", ""));
                    } else if (it != null && it != JSONObject.NULL) {
                        text = clean(String.valueOf(it));
                    }
                    if (name.isEmpty() && text.isEmpty()) {
                        continue;
                    }
                    JSONObject x = new JSONObject();
                    x.put("name", clip(name, 24));
                    x.put("text", clip(text, 120));
                    items.put(x);
                }
                if (items.length() > 0) {
                    JSONObject blk = new JSONObject();
                    blk.put("list", items);
                    out.put(blk);
                }
                continue;
            }

            JSONArray prices = b.optJSONArray("prices");
            if (prices != null) {
                JSONArray items = new JSONArray();
                for (int j = 0; j < prices.length() && items.length() < 6; j++) {
                    Object it = prices.opt(j);
                    if (!(it instanceof JSONObject)) {
                        continue;
                    }
                    JSONObject po = (JSONObject) it;
                    String label = clean(po.optString("label", ""));
                    String value = clean(po.optString("value", ""));
                    if (label.isEmpty() && value.isEmpty()) {
                        continue;
                    }
                    JSONObject x = new JSONObject();
                    x.put("label", clip(label, 20));
                    x.put("value", clip(value, 20));
                    if (po.optBoolean("highlight", false)) {
                        x.put("highlight", true);
                    }
                    items.put(x);
                }
                if (items.length() > 0) {
                    JSONObject blk = new JSONObject();
                    blk.put("prices", items);
                    out.put(blk);
                }
                continue;
            }

            String text = clean(b.optString("text", ""));
            if (!text.isEmpty()) {
                out.put(clip(text, 600));
            }
        }
        return out;
    }

    private static JSONArray paragraphs(JSONArray src, int max, int maxLen) throws Exception {
        JSONArray out = new JSONArray();
        if (src == null) {
            return out;
        }
        for (int i = 0; i < src.length() && out.length() < max; i++) {
            Object o = src.opt(i);
            String s;
            if (o instanceof JSONObject) {
                s = ((JSONObject) o).optString("text", "");
            } else if (o == null || o == JSONObject.NULL) {
                s = "";
            } else {
                s = String.valueOf(o);
            }
            s = clean(s);
            if (!s.isEmpty()) {
                out.put(clip(s, maxLen));
            }
        }
        return out;
    }

    private static String clean(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\r\n", "\n").replace('\r', '\n').trim();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
