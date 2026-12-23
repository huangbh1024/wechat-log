package com.huangbh.wxlog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * OpenAI 兼容的 chat/completions 调用（纯 HttpURLConnection，不依赖第三方 SDK）。
 * 只在微信进程内使用：Base URL / Key 来自用户在微信内填写的配置。
 */
final class AiClient {
    private AiClient() {}

    static final int MAX_TOKENS = 8000;

    /** 输出被 max_tokens 截断后最多续写的次数 */
    private static final int MAX_CONTINUES = 3;

    /** 一次 chat/completions 调用的结果 */
    static final class Reply {
        final String content;
        final String finishReason;

        Reply(String content, String finishReason) {
            this.content = content;
            this.finishReason = finishReason == null ? "" : finishReason;
        }
    }

    /**
     * 调接口拿完整的文本输出。模型写太长被 max_tokens 截断（finish_reason=length）时，
     * 把已输出的部分作为 assistant 历史让模型接着写，避免 JSON 半截无法解析。
     */
    static String chat(AiSettings cfg, String systemPrompt, String userPrompt) throws Exception {
        JSONArray msgs = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", systemPrompt);
        msgs.put(sys);
        JSONObject um = new JSONObject();
        um.put("role", "user");
        um.put("content", userPrompt);
        msgs.put(um);

        StringBuilder all = new StringBuilder();
        for (int round = 0; round <= MAX_CONTINUES; round++) {
            Reply r = request(cfg, msgs);
            all.append(r.content);
            if (!"length".equals(r.finishReason)) {
                return all.toString();
            }
            ChatHook.log("ai output truncated at " + all.length() + " chars, continue round " + (round + 1));
            if (round == MAX_CONTINUES) {
                break;
            }
            JSONObject prev = new JSONObject();
            prev.put("role", "assistant");
            prev.put("content", r.content);
            msgs.put(prev);
            JSONObject cont = new JSONObject();
            cont.put("role", "user");
            cont.put("content", "你上一条输出因长度上限被截断了。请从断点处继续输出剩余内容："
                    + "只输出剩余部分，不要重复已经输出过的内容，不要解释，不要加代码块标记。");
            msgs.put(cont);
        }
        throw new Exception("AI 输出过长（续写 " + MAX_CONTINUES + " 次仍未结束），请缩小总结的时间范围后重试");
    }

    /** 发一次 chat/completions 请求，返回 content 与 finish_reason */
    private static Reply request(AiSettings cfg, JSONArray msgs) throws Exception {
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
                throw new Exception(mapHttpError(code, resp));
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
            return new Reply(text.toString(), finish);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String mapHttpError(int code, String resp) {
        String body = clip(resp == null ? "" : resp.trim(), 300);
        if (code == 401 || code == 403) {
            return "AI 鉴权失败（HTTP " + code + "），请检查 API Key 是否正确";
        }
        if (code == 404) {
            return "接口地址不存在（HTTP 404），请检查 Base URL 是否填写正确";
        }
        if (code == 429) {
            return "请求过于频繁或额度不足（HTTP 429）" + (body.isEmpty() ? "" : ": " + body);
        }
        if (code >= 500) {
            return "AI 服务端错误（HTTP " + code + "）" + (body.isEmpty() ? "" : ": " + body);
        }
        return "AI 接口调用失败（HTTP " + code + "）" + (body.isEmpty() ? "" : ": " + body);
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

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
