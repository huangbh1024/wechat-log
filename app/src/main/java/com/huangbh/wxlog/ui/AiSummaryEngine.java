package com.huangbh.wxlog.ui;

import android.content.Context;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.huangbh.wxlog.MessageParser;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 调用 Claude API 对查询结果做分析与总结。
 *
 * - 使用官方 Anthropic Java SDK；
 * - API Key 只保存在模块 APP 的本机 SharedPreferences 中，不写入日志、不发给除 Anthropic 以外的任何地址；
 * - 输入是用户查询出来的聊天记录 JSON；若传入 Context，会把本地留痕存储中
 *   同一会话、同一时间段的「已撤回消息」合并进来，并带有 [已撤回留痕] 特殊标注；
 * - 输出是结构化的总结 JSON，供 SummaryImageRenderer 渲染成图片。
 */
public final class AiSummaryEngine {
    private AiSummaryEngine() {}

    private static final long MAX_TOKENS = 8000L;
    /** 超过该字符数直接报错，让用户缩小范围，而不是静默截断聊天记录 */
    private static final int MAX_TRANSCRIPT_CHARS = 300_000;

    private static final String SYSTEM_PROMPT =
            "你是一个聊天记录分析助手。用户会提供一段微信聊天记录（可能是私聊，也可能是多人群聊）。"
                    + "请只基于聊天内容进行总结分析，不要编造记录中不存在的事实；"
                    + "如果内容过少、无意义或无法判断，请在 overview 中如实说明。\n"
                    + "重要：聊天记录中带有 [已撤回留痕] 前缀的行，是本地留痕保存的、已经被撤回的消息。"
                    + "请把它们纳入分析，但必须明确区分并特殊标注："
                    + "1) 只要总结内容涉及已撤回消息，就在相关句子末尾标注「（含已撤回消息）」；"
                    + "2) 如果 quotes 引用了已撤回消息，必须在 text 开头加上「[已撤回] 」；"
                    + "3) 把涉及已撤回消息的要点单独写入 revoked_notes。\n"
                    + "请严格只输出一个 JSON 对象，不要输出 Markdown 代码块标记，也不要输出任何额外文字。\n"
                    + "JSON 结构必须为：\n"
                    + "{\n"
                    + "  \"title\": \"不超过 18 字的标题\",\n"
                    + "  \"subtitle\": \"一句话副标题，不超过 30 字\",\n"
                    + "  \"overview\": \"2-4 句话的整体概括（若包含已撤回消息需标注）\",\n"
                    + "  \"topics\": [{\"name\": \"话题名（不超过 8 字）\", \"detail\": \"该话题的简要说明（不超过 40 字）\"}],\n"
                    + "  \"key_points\": [\"关键信息或结论，每条不超过 40 字，最多 6 条\"],\n"
                    + "  \"quotes\": [{\"sender\": \"发言人\", \"text\": \"值得展示的原话，不超过 50 字\"}],\n"
                    + "  \"revoked_notes\": [\"涉及已撤回消息的要点，每条不超过 40 字，最多 4 条；没有则返回空数组\"],\n"
                    + "  \"action_items\": [\"待办、约定或需要跟进的事项，每条不超过 40 字，最多 4 条\"],\n"
                    + "  \"sentiment\": \"整体氛围，一句话（如：轻松协作、讨论热烈、情绪紧张）\"\n"
                    + "}\n"
                    + "要求：topics 2-5 个；quotes 最多 3 条且必须来自聊天记录原文；"
                    + "没有 action_items 或 revoked_notes 时返回空数组 []；所有字段都必须出现。";

    /**
     * 兼容旧调用：按 Anthropic 协议 + 传入的 API Key 总结，不合并留痕的撤回消息。
     */
    public static JSONObject summarize(String apiKey, JSONObject queryResult) throws Exception {
        AiConfig cfg = new AiConfig(AiConfig.PROVIDER_ANTHROPIC,
                AiConfig.DEFAULT_ANTHROPIC_BASE_URL, AiConfig.DEFAULT_ANTHROPIC_MODEL, apiKey);
        return summarizeInternal(cfg, queryResult);
    }

    /**
     * 兼容旧调用：使用默认 Anthropic 配置。
     */
    public static JSONObject summarize(Context ctx, String apiKey, JSONObject queryResult) throws Exception {
        AiConfig cfg = new AiConfig(AiConfig.PROVIDER_ANTHROPIC,
                AiConfig.DEFAULT_ANTHROPIC_BASE_URL, AiConfig.DEFAULT_ANTHROPIC_MODEL, apiKey);
        return summarize(ctx, cfg, queryResult);
    }

    /**
     * 推荐调用：配置来自 APP 内填写的 AiConfig（Base URL / Model / API Key 均可变），
     * 并自动从本地留痕存储合并同一会话、同一时间段的已撤回消息做特殊标注。
     */
    public static JSONObject summarize(Context ctx, AiConfig cfg, JSONObject queryResult) throws Exception {
        if (cfg == null) {
            throw new IllegalArgumentException("请先在 APP 中填写 AI 配置");
        }
        cfg.validate();
        JSONObject merged = mergeRevoked(ctx, queryResult);
        return summarizeInternal(cfg, merged);
    }

    private static JSONObject summarizeInternal(AiConfig cfg, JSONObject queryResult) throws Exception {
        if (queryResult == null || !queryResult.optBoolean("ok", false)) {
            throw new IllegalArgumentException("请先成功查询一次聊天记录");
        }
        JSONObject talker = queryResult.optJSONObject("talker");
        JSONArray messages = queryResult.optJSONArray("messages");
        if (talker == null || messages == null || messages.length() == 0) {
            throw new IllegalArgumentException("当前查询结果没有可总结的消息");
        }

        String chatName = talker.optString("name", talker.optString("username", "未知会话"));
        boolean isGroup = talker.optBoolean("isGroup", false)
                || talker.optString("username", "").endsWith("@chatroom");

        StringBuilder transcript = new StringBuilder();
        String firstTime = null;
        String lastTime = null;
        JSONArray revokedForSummary = new JSONArray();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) {
                continue;
            }
            String time = m.optString("time", "");
            if (firstTime == null) {
                firstTime = time;
            }
            lastTime = time;
            String sender = m.optString("senderName", "");
            if (sender.isEmpty()) {
                sender = m.optInt("isSend", 0) == 1 ? "我" : "未知成员";
            }
            String content = m.optString("content", "");
            boolean revoked = m.optBoolean("revoked", false);
            if (revoked) {
                transcript.append("[已撤回留痕] ");
                JSONObject r = new JSONObject();
                r.put("sender", m.optString("sender", ""));
                r.put("senderName", sender);
                r.put("time", time);
                r.put("typeName", m.optString("typeName", ""));
                r.put("content", content);
                r.put("revokedTime", m.optString("revokedTime", ""));
                revokedForSummary.put(r);
            }
            transcript.append('[').append(time).append("] ")
                    .append(sender).append(": ").append(content).append('\n');
        }
        if (transcript.length() == 0) {
            throw new IllegalArgumentException("当前查询结果没有可总结的消息");
        }
        if (transcript.length() > MAX_TRANSCRIPT_CHARS) {
            throw new IllegalArgumentException("聊天记录过长（约 " + transcript.length()
                    + " 字符，上限 " + MAX_TRANSCRIPT_CHARS + "），请缩小时间范围或减少条数后重新查询");
        }

        String userPrompt =
                "【会话】" + chatName + "（" + (isGroup ? "群聊" : "私聊") + "）\n"
                        + "【消息条数】" + messages.length() + "（其中已撤回留痕消息 "
                        + revokedForSummary.length() + " 条）\n"
                        + "【时间范围】" + (firstTime == null ? "" : firstTime)
                        + (lastTime == null || lastTime.equals(firstTime) ? "" : " ~ " + lastTime) + "\n"
                        + "【聊天记录】\n" + transcript;

        String rawText;
        if (cfg.isOpenAiCompatible()) {
            // DeepSeek 等 OpenAI 兼容接口：POST {baseUrl}/chat/completions
            rawText = callOpenAiCompatible(cfg, SYSTEM_PROMPT, userPrompt);
        } else {
            rawText = callAnthropic(cfg, SYSTEM_PROMPT, userPrompt);
        }

        JSONObject summary = parseSummary(rawText);
        summary.put("chatName", chatName);
        summary.put("isGroup", isGroup);
        summary.put("messageCount", messages.length());
        summary.put("revokedCount", revokedForSummary.length());
        summary.put("revokedMessages", revokedForSummary);
        summary.put("range", firstTime == null ? "" : (firstTime + (lastTime == null || lastTime.equals(firstTime) ? "" : " ~ " + lastTime)));
        summary.put("generatedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        summary.put("model", cfg.model);
        summary.put("provider", cfg.provider);
        return summary;
    }

    private static String callAnthropic(AiConfig cfg, String systemPrompt, String userPrompt) throws Exception {
        AnthropicClient client = AnthropicOkHttpClient.builder()
                .apiKey(cfg.apiKey)
                .baseUrl(cfg.anthropicBaseUrl())
                .timeout(Duration.ofSeconds(180))
                .build();

        MessageCreateParams params = MessageCreateParams.builder()
                .model(cfg.model)
                .maxTokens(MAX_TOKENS)
                .system(systemPrompt)
                .addUserMessage(userPrompt)
                // 启用服务端拒答回退（server-side fallback），降低被安全分类器误拒的概率
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .fallbacksDefault()
                .build();

        BetaMessage response;
        try {
            response = client.beta().messages().create(params);
        } catch (AnthropicServiceException e) {
            throw new Exception(mapServiceError(e));
        } catch (AnthropicException e) {
            throw new Exception("网络或 SDK 错误: " + e.getMessage());
        }

        if (response.stopReason().isPresent()) {
            BetaStopReason reason = response.stopReason().get();
            if (BetaStopReason.REFUSAL.equals(reason)) {
                String detail = response.stopDetails()
                        .flatMap(d -> d.explanation())
                        .orElse("模型拒绝处理该请求");
                throw new Exception("AI 拒绝总结: " + detail);
            }
            if (BetaStopReason.MAX_TOKENS.equals(reason)) {
                throw new Exception("AI 输出被截断，请重试或减少聊天记录条数");
            }
        }

        StringBuilder text = new StringBuilder();
        for (BetaContentBlock block : response.content()) {
            block.text().ifPresent(t -> text.append(t.text()));
        }
        return text.toString();
    }

    /**
     * OpenAI 兼容协议（DeepSeek 等）的非流式 /chat/completions 调用。
     * 只用标准 HttpURLConnection，不引入额外 SDK。
     */
    private static String callOpenAiCompatible(AiConfig cfg, String systemPrompt, String userPrompt) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(cfg.chatCompletionsUrl());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(180_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey);
            conn.setRequestProperty("Accept", "application/json");

            JSONObject body = new JSONObject();
            body.put("model", cfg.model);
            JSONArray msgs = new JSONArray();
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", systemPrompt);
            msgs.put(sys);
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", userPrompt);
            msgs.put(um);
            body.put("messages", msgs);
            body.put("max_tokens", MAX_TOKENS);
            body.put("stream", false);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String resp = readAll(is);
            if (code < 200 || code >= 300) {
                throw new Exception(mapOpenAiHttpError(code, resp));
            }

            JSONObject obj = new JSONObject(resp);
            if (obj.has("error") && !obj.isNull("error")) {
                JSONObject err = obj.optJSONObject("error");
                String msg = err != null ? err.optString("message", err.toString()) : obj.optString("error");
                throw new Exception("接口返回错误: " + clip(msg, 200));
            }
            JSONArray choices = obj.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                throw new Exception("接口返回缺少 choices: " + clip(resp, 200));
            }
            JSONObject choice = choices.optJSONObject(0);
            if (choice == null) {
                throw new Exception("接口返回 choices 格式异常");
            }
            String finish = choice.optString("finish_reason", "");
            if ("length".equals(finish)) {
                throw new Exception("AI 输出被截断，请重试或减少聊天记录条数");
            }
            if ("content_filter".equals(finish) || "safety".equals(finish)) {
                throw new Exception("AI 拒绝总结（内容过滤）");
            }
            JSONObject message = choice.optJSONObject("message");
            if (message == null) {
                throw new Exception("接口返回缺少 message");
            }
            Object contentObj = message.opt("content");
            StringBuilder text = new StringBuilder();
            if (contentObj instanceof String) {
                text.append((String) contentObj);
            } else if (contentObj instanceof JSONArray) {
                JSONArray parts = (JSONArray) contentObj;
                for (int i = 0; i < parts.length(); i++) {
                    Object p = parts.opt(i);
                    if (p instanceof JSONObject) {
                        text.append(((JSONObject) p).optString("text", ""));
                    } else if (p != null) {
                        text.append(String.valueOf(p));
                    }
                }
            }
            if (text.toString().trim().isEmpty()) {
                throw new Exception("AI 返回内容为空");
            }
            return text.toString();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) > 0) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    private static String mapOpenAiHttpError(int code, String resp) {
        String detail = "";
        try {
            JSONObject o = new JSONObject(resp);
            JSONObject err = o.optJSONObject("error");
            if (err != null) {
                detail = err.optString("message", "");
            } else {
                detail = o.optString("message", "");
            }
        } catch (Throwable ignored) {
            detail = clip(resp == null ? "" : resp.trim(), 160);
        }
        if (code == 401 || code == 403) {
            return "API Key 无效或无权限（HTTP " + code + "）" + (detail.isEmpty() ? "" : ": " + detail);
        }
        if (code == 429) {
            return "请求过于频繁或额度不足（HTTP 429），请稍后重试";
        }
        if (code == 404) {
            return "接口地址或模型不存在（HTTP 404），请检查 Base URL 与 Model" + (detail.isEmpty() ? "" : ": " + detail);
        }
        if (code == 400) {
            return "请求参数错误（HTTP 400）" + (detail.isEmpty() ? "" : ": " + detail);
        }
        if (code >= 500) {
            return "AI 服务暂时不可用（HTTP " + code + "），请稍后重试";
        }
        return "AI 接口错误（HTTP " + code + "）" + (detail.isEmpty() ? "" : ": " + detail);
    }

    /**
     * 把本地留痕存储中同会话、同时间段的已撤回消息合并进查询结果，并标记 revoked=true。
     * 若没有可合并的留痕，原样返回。
     */
    private static JSONObject mergeRevoked(Context ctx, JSONObject queryResult) throws Exception {
        if (ctx == null || queryResult == null) {
            return queryResult;
        }
        JSONObject talker = queryResult.optJSONObject("talker");
        JSONArray messages = queryResult.optJSONArray("messages");
        if (talker == null || messages == null) {
            return queryResult;
        }
        String talkerId = talker.optString("username", "");
        if (talkerId.isEmpty()) {
            return queryResult;
        }

        JSONObject query = queryResult.optJSONObject("query");
        long startMs = query == null ? 0L : query.optLong("startMs", 0L);
        long endMs = query == null ? 0L : query.optLong("endMs", 0L);

        long minMsgTs = Long.MAX_VALUE;
        long maxMsgTs = 0L;
        Set<Long> existingSvrIds = new HashSet<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) {
                continue;
            }
            long ts = m.optLong("ts", 0L);
            if (ts > 0L) {
                minMsgTs = Math.min(minMsgTs, ts);
                maxMsgTs = Math.max(maxMsgTs, ts);
            }
            long sid = m.optLong("msgSvrId", 0L);
            if (sid != 0L) {
                existingSvrIds.add(sid);
            }
        }
        if (startMs <= 0L && minMsgTs != Long.MAX_VALUE) {
            startMs = minMsgTs * 1000L;
        }
        if (endMs <= 0L && maxMsgTs > 0L) {
            endMs = maxMsgTs * 1000L + 999L; // 结束时间包含该秒
        }
        if (endMs <= 0L) {
            endMs = System.currentTimeMillis() + 60_000L;
        }
        if (startMs < 0L) {
            startMs = 0L;
        }

        JSONArray archived = RevokedStore.list(ctx);
        List<JSONObject> all = new ArrayList<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null) {
                all.add(m);
            }
        }
        int added = 0;
        for (int i = 0; i < archived.length(); i++) {
            JSONObject r = archived.optJSONObject(i);
            if (r == null) {
                continue;
            }
            if (!talkerId.equals(r.optString("talker", ""))) {
                continue;
            }
            long ts = r.optLong("ts", 0L);
            long tsMs = ts * 1000L;
            if (ts <= 0L || tsMs < startMs || tsMs > endMs) {
                continue;
            }
            long sid = r.optLong("msgSvrId", 0L);
            if (sid != 0L && existingSvrIds.contains(sid)) {
                continue;
            }
            JSONObject m = new JSONObject();
            m.put("msgSvrId", sid);
            m.put("msgId", r.optLong("msgId", 0L));
            m.put("ts", ts);
            String time = r.optString("time", "");
            m.put("time", time.isEmpty() ? MessageParser.formatTime(ts) : time);
            m.put("type", r.optInt("type", 1));
            m.put("typeName", r.optString("typeName", ""));
            String sender = r.optString("sender", "");
            m.put("isSend", "self".equals(sender) ? 1 : 0);
            m.put("sender", sender);
            m.put("senderName", r.optString("senderName", ""));
            m.put("content", r.optString("content", ""));
            m.put("revoked", true);
            m.put("revokedTime", r.optString("revokedTime", ""));
            all.add(m);
            added++;
        }
        if (added == 0) {
            return queryResult;
        }

        Collections.sort(all, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return Long.compare(a.optLong("ts", 0L), b.optLong("ts", 0L));
            }
        });
        JSONArray merged = new JSONArray();
        for (JSONObject m : all) {
            merged.put(m);
        }

        JSONObject out = new JSONObject();
        Iterator<String> keys = queryResult.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            out.put(k, queryResult.opt(k));
        }
        out.put("messages", merged);
        out.put("revokedMergedCount", added);
        return out;
    }

    private static String mapServiceError(AnthropicServiceException e) {
        int code = e.statusCode();
        String type = e.type().map(Object::toString).orElse("");
        if (code == 401 || code == 403) {
            return "API Key 无效或无权限（HTTP " + code + "）";
        }
        if (code == 429) {
            return "请求过于频繁或额度不足（HTTP 429），请稍后重试";
        }
        if (code == 400) {
            return "请求参数错误（HTTP 400）: " + type;
        }
        if (code >= 500) {
            return "Anthropic 服务暂时不可用（HTTP " + code + "），请稍后重试";
        }
        return "Anthropic API 错误（HTTP " + code + "）: " + type;
    }

    private static JSONObject parseSummary(String raw) throws Exception {
        if (raw == null || raw.trim().isEmpty()) {
            throw new Exception("AI 返回内容为空");
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new Exception("AI 返回内容不是 JSON: " + clip(raw.trim(), 120));
        }
        JSONObject obj;
        try {
            obj = new JSONObject(raw.substring(start, end + 1));
        } catch (Throwable t) {
            throw new Exception("AI 返回 JSON 解析失败: " + t.getMessage());
        }
        JSONObject out = new JSONObject();
        out.put("title", clip(obj.optString("title", "聊天总结").trim(), 40));
        out.put("subtitle", clip(obj.optString("subtitle", "").trim(), 80));
        out.put("overview", clip(obj.optString("overview", "").trim(), 600));
        out.put("topics", normalizeTopics(obj.optJSONArray("topics")));
        out.put("key_points", normalizeStrings(obj.optJSONArray("key_points"), 8));
        out.put("quotes", normalizeQuotes(obj.optJSONArray("quotes")));
        out.put("revoked_notes", normalizeStrings(obj.optJSONArray("revoked_notes"), 5));
        out.put("action_items", normalizeStrings(obj.optJSONArray("action_items"), 6));
        out.put("sentiment", clip(obj.optString("sentiment", "").trim(), 120));

        if (out.optString("overview").isEmpty()
                && out.optJSONArray("topics").length() == 0
                && out.optJSONArray("key_points").length() == 0) {
            throw new Exception("AI 返回的总结内容为空");
        }
        return out;
    }

    private static JSONArray normalizeTopics(JSONArray src) throws Exception {
        JSONArray out = new JSONArray();
        if (src != null) {
            for (int i = 0; i < src.length() && out.length() < 5; i++) {
                Object item = src.opt(i);
                JSONObject t = new JSONObject();
                if (item instanceof JSONObject) {
                    JSONObject o = (JSONObject) item;
                    t.put("name", clip(o.optString("name", "").trim(), 24));
                    t.put("detail", clip(o.optString("detail", "").trim(), 120));
                } else if (item != null) {
                    t.put("name", clip(String.valueOf(item).trim(), 24));
                    t.put("detail", "");
                }
                if (!t.optString("name").isEmpty()) {
                    out.put(t);
                }
            }
        }
        return out;
    }

    private static JSONArray normalizeStrings(JSONArray src, int max) throws Exception {
        JSONArray out = new JSONArray();
        if (src != null) {
            for (int i = 0; i < src.length() && out.length() < max; i++) {
                String s = src.optString(i, "").trim();
                if (!s.isEmpty()) {
                    out.put(clip(s, 160));
                }
            }
        }
        return out;
    }

    private static JSONArray normalizeQuotes(JSONArray src) throws Exception {
        JSONArray out = new JSONArray();
        if (src != null) {
            for (int i = 0; i < src.length() && out.length() < 3; i++) {
                Object item = src.opt(i);
                JSONObject q = new JSONObject();
                if (item instanceof JSONObject) {
                    JSONObject o = (JSONObject) item;
                    q.put("sender", clip(o.optString("sender", "").trim(), 30));
                    q.put("text", clip(o.optString("text", "").trim(), 160));
                } else if (item != null) {
                    q.put("sender", "");
                    q.put("text", clip(String.valueOf(item).trim(), 160));
                }
                if (!q.optString("text").isEmpty()) {
                    out.put(q);
                }
            }
        }
        return out;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }
}
