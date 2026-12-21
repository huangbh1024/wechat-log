package com.huangbh.wxlog;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.StringReader;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 消息类型映射与内容渲染。只做只读文本化处理，不落盘、不打印日志。
 */
public final class MessageParser {
    private MessageParser() {}

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public static String formatTime(long epochMillis) {
        try {
            return TIME_FMT.format(Instant.ofEpochMilli(epochMillis));
        } catch (Throwable t) {
            return String.valueOf(epochMillis);
        }
    }

    public static String typeName(int type) {
        switch (type) {
            case 1: return "文本";
            case 3: return "图片";
            case 34: return "语音";
            case 37: return "好友请求";
            case 42: return "名片";
            case 43: return "视频";
            case 47: return "表情";
            case 48: return "位置";
            case 49: return "链接/文件/引用";
            case 50: return "通话";
            case 51: return "状态同步";
            case 62: return "视频";
            case 10000: return "系统消息";
            case 10002: return "系统消息";
            case 10003: return "系统消息";
            // 微信 8.x 的「打包 type」：低 16 位是经典类型，高位是子类型
            case 1090519089: return "文件";
            case 436207665: return "红包";
            case 419430449: return "转账";
            case 1040187441: return "音乐";
            default: {
                int base = type & 0xFFFF;
                if (base != 0 && base != type) {
                    return typeName(base);
                }
                return "其他(" + type + ")";
            }
        }
    }

    public static String render(int type, String content) {
        try {
            int base = type & 0xFFFF;
            if (base != 0 && base != type) {
                // 微信 8.x 的打包 type（如 1090519089 = 0x41000031）按低 16 位的经典类型渲染
                return render(base, content);
            }
            switch (type) {
                case 1:
                    return truncate(content == null ? "" : content, 4000);
                case 3: return "[图片]";
                case 34: return "[语音]";
                case 43:
                case 62: return "[视频]";
                case 47: return "[表情]";
                case 48: return "[位置]";
                case 42: return "[名片]";
                case 50: return "[通话]";
                case 10000:
                case 10002:
                case 10003: {
                    String s = oneLine(stripXml(content));
                    return s.isEmpty() ? "[系统消息]" : "[系统消息] " + truncate(s, 200);
                }
                case 49:
                    return parseAppMsg(content);
                default: {
                    String s = oneLine(stripXml(content));
                    return s.isEmpty() ? "[消息 type=" + type + "]" : truncate(s, 300);
                }
            }
        } catch (Throwable t) {
            String s = oneLine(stripXml(content));
            return s.isEmpty() ? "[消息 type=" + type + "]" : truncate(s, 300);
        }
    }

    /**
     * 解析 type=49 的 appmsg XML，提取标题/描述/引用内容，避免把整段 XML 返回给前端。
     */
    private static String parseAppMsg(String xml) {
        if (xml == null || xml.isEmpty()) {
            return "[链接/文件]";
        }
        String title = null;
        String des = null;
        String referName = null;
        String referContent = null;
        try {
            XmlPullParser p = Xml.newPullParser();
            p.setInput(new StringReader(xml));
            int ev = p.getEventType();
            boolean inRefer = false;
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    String n = p.getName();
                    if ("refermsg".equals(n)) {
                        inRefer = true;
                    } else if ("title".equals(n) && !inRefer && title == null) {
                        title = safe(p.nextText());
                    } else if ("des".equals(n) && !inRefer && des == null) {
                        des = safe(p.nextText());
                    } else if ("displayname".equals(n) && inRefer && referName == null) {
                        referName = safe(p.nextText());
                    } else if ("content".equals(n) && inRefer && referContent == null) {
                        referContent = safe(p.nextText());
                    }
                } else if (ev == XmlPullParser.END_TAG && "refermsg".equals(p.getName())) {
                    inRefer = false;
                }
                ev = p.next();
            }
        } catch (Throwable ignored) {
        }

        StringBuilder sb = new StringBuilder();
        if (title != null && !title.isEmpty()) {
            sb.append(oneLine(title));
        }
        if (des != null && !des.isEmpty()) {
            String d = oneLine(des);
            if (sb.length() > 0) {
                if (!sb.toString().contains(d)) {
                    sb.append(" | ").append(d);
                }
            } else {
                sb.append(d);
            }
        }
        if (referName != null || referContent != null) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("[引用 ")
                    .append(referName == null ? "" : oneLine(referName))
                    .append(": ")
                    .append(truncate(oneLine(stripXml(referContent == null ? "" : referContent)), 80))
                    .append(']');
        }
        if (sb.length() == 0) {
            String fallback = oneLine(stripXml(xml));
            return fallback.isEmpty() ? "[链接/文件]" : truncate(fallback, 200);
        }
        return truncate(sb.toString(), 1000);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("\\s+", " ").trim();
    }

    static String stripXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("<[^>]*>", " ");
    }

    public static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…";
    }
}
