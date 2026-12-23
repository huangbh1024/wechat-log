package com.huangbh.wxlog;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从「@我 + 关键词」的正文里识别自然语言时间，转成 [startMs, endMs]。
 *
 * 支持：
 * - 今天 / 昨天 / 前天 / 大前天、昨晚 / 今晚 / 今早
 * - 具体日期：12月20日、12月20号、2026-12-20、2026年12月20日、20日
 * - 时段：凌晨 / 早上 / 上午 / 中午 / 下午 / 傍晚 / 晚上 / 深夜
 * - 时间段：下午2点到4点、上午9点半到11点、14:00-16:00、下午三点至五点
 * - 相对时间：最近两小时、过去30分钟、近3天
 * - 周 / 月：上周、本周、上个月、本月
 *
 * 解析不出来返回 null（调用方沿用默认的「今天」）。
 */
final class TimeRangeParser {
    private TimeRangeParser() {}

    static final class Range {
        final long startMs;
        final long endMs;
        final String label;

        Range(long startMs, long endMs, String label) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.label = label;
        }
    }

    private static final DateTimeFormatter LABEL_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final String CN_NUM = "[零一二两三四五六七八九十百]+";
    private static final String PERIOD = "(凌晨|早晨|早上|上午|中午|下午|傍晚|晚上|夜里|深夜|半夜)";

    private static final Pattern DATE_FULL = Pattern.compile(
            "(\\d{4})\\s*[-/.年]\\s*(\\d{1,2})\\s*[-/.月]\\s*(\\d{1,2})\\s*[日号]?");
    private static final Pattern DATE_MD = Pattern.compile("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]?");
    private static final Pattern DATE_D = Pattern.compile("(?<!\\d)(\\d{1,2})\\s*[日号]");
    private static final Pattern SPAN = Pattern.compile(
            "(?:最近|过去|近)\\s*(?:(" + CN_NUM + "|\\d+(?:\\.\\d+)?)\\s*个?\\s*(分钟|小时|钟头|天|周|星期|个月)"
                    + "|半个?\\s*(小时|天))");
    private static final Pattern TIME_TOKEN = Pattern.compile(
            "(?:" + PERIOD + ")?\\s*(\\d{1,2}|" + CN_NUM + ")\\s*(?:[:：]\\s*(\\d{2})|点(?:钟)?|时)"
                    + "(?:\\s*(半)|\\s*(\\d{1,2})\\s*分?)?");

    static Range parse(String raw, long nowMs) {
        if (raw == null) {
            return null;
        }
        String text = normalize(raw);
        if (text.isEmpty()) {
            return null;
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone);
        LocalDate today = now.toLocalDate();

        String period = null;
        boolean explicitDate = false;
        LocalDate date = null;

        // 1) 相对日 / 复合词
        if (text.contains("大前天")) {
            date = today.minusDays(3);
            explicitDate = true;
        } else if (text.contains("前天")) {
            date = today.minusDays(2);
            explicitDate = true;
        } else if (text.contains("昨天") || text.contains("昨日")) {
            date = today.minusDays(1);
            explicitDate = true;
        } else if (text.contains("今天") || text.contains("今日") || text.contains("本日")) {
            date = today;
            explicitDate = true;
        }
        if (text.contains("昨晚")) {
            if (date == null) {
                date = today.minusDays(1);
                explicitDate = true;
            }
            period = "晚上";
        } else if (text.contains("今晚")) {
            if (date == null) {
                date = today;
                explicitDate = true;
            }
            period = "晚上";
        } else if (text.contains("今早")) {
            if (date == null) {
                date = today;
                explicitDate = true;
            }
            period = "早上";
        }

        // 2) 明确日期
        if (date == null) {
            Matcher m = DATE_FULL.matcher(text);
            if (m.find()) {
                LocalDate d = safeDate(num(m.group(1)), num(m.group(2)), num(m.group(3)));
                if (d != null) {
                    date = d;
                    explicitDate = true;
                }
            }
        }
        if (date == null) {
            Matcher m = DATE_MD.matcher(text);
            if (m.find()) {
                int month = num(m.group(1));
                int day = num(m.group(2));
                LocalDate d = safeDate(today.getYear(), month, day);
                if (d != null) {
                    date = d;
                    explicitDate = true;
                }
            }
        }
        if (date == null) {
            Matcher m = DATE_D.matcher(text);
            if (m.find()) {
                int day = num(m.group(1));
                LocalDate d = safeDate(today.getYear(), today.getMonthValue(), day);
                if (d != null) {
                    date = d;
                    explicitDate = true;
                }
            }
        }

        // 3) 周 / 月
        if (date == null && text.contains("上周")) {
            LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate start = monday.minusWeeks(1);
            return wholeRange(start, start.plusDays(6), zone);
        }
        if (date == null && (text.contains("本周") || text.contains("这周") || text.contains("这个星期"))) {
            LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            return wholeRange(monday, today, zone);
        }
        if (date == null && (text.contains("上个月") || text.contains("上月"))) {
            LocalDate first = today.withDayOfMonth(1).minusMonths(1);
            return wholeRange(first, first.withDayOfMonth(first.lengthOfMonth()), zone);
        }
        if (date == null && (text.contains("本月") || text.contains("这个月"))) {
            LocalDate first = today.withDayOfMonth(1);
            return wholeRange(first, today, zone);
        }

        // 4) 最近 N 分钟/小时/天
        Matcher span = SPAN.matcher(text);
        if (span.find()) {
            long spanMs;
            if (span.group(3) != null) {
                spanMs = "天".equals(span.group(3)) ? 12L * 3600_000L : 30L * 60_000L;
            } else {
                double v = numDouble(span.group(1));
                String unit = span.group(2);
                if ("分钟".equals(unit)) {
                    spanMs = (long) (v * 60_000L);
                } else if ("小时".equals(unit) || "钟头".equals(unit)) {
                    spanMs = (long) (v * 3600_000L);
                } else if ("天".equals(unit)) {
                    spanMs = (long) (v * 24 * 3600_000L);
                } else if ("周".equals(unit) || "星期".equals(unit)) {
                    spanMs = (long) (v * 7 * 24 * 3600_000L);
                } else {
                    spanMs = (long) (v * 30 * 24 * 3600_000L);
                }
            }
            if (spanMs > 0) {
                long start = nowMs - spanMs;
                return new Range(start, nowMs, label(start, nowMs));
            }
        }

        // 5) 时段词
        Matcher pm = Pattern.compile(PERIOD).matcher(text);
        String globalPeriod = null;
        if (pm.find()) {
            globalPeriod = pm.group(1);
        }
        if (period == null) {
            period = globalPeriod;
        }

        // 6) 时间点 / 时间段
        List<TimeToken> tokens = new ArrayList<>();
        Matcher tm = TIME_TOKEN.matcher(text);
        while (tm.find()) {
            TimeToken t = new TimeToken();
            t.period = tm.group(1);
            t.hour = num(tm.group(2));
            if (tm.group(3) != null) {
                t.minute = num(tm.group(3));
            } else if (tm.group(4) != null) {
                t.minute = 30;
            } else if (tm.group(5) != null) {
                t.minute = num(tm.group(5));
            }
            if (t.hour > 24 || t.minute > 59) {
                continue;
            }
            tokens.add(t);
        }

        LocalDate baseDate = date;
        if (baseDate == null) {
            baseDate = today;
        }

        if (!tokens.isEmpty()) {
            // 后一个时间点没写上午/下午时，沿用前一个的时段
            String carry = period;
            for (TimeToken t : tokens) {
                if (t.period == null) {
                    t.period = carry;
                } else {
                    carry = t.period;
                }
            }
            TimeToken first = tokens.get(0);
            LocalTime startTime = LocalTime.of(adjustHour(first), Math.min(first.minute, 59));
            if (tokens.size() >= 2) {
                TimeToken second = tokens.get(1);
                LocalTime endTime = LocalTime.of(adjustHour(second), Math.min(second.minute, 59));
                LocalDateTime s = LocalDateTime.of(baseDate, startTime);
                LocalDateTime e = LocalDateTime.of(baseDate, endTime);
                if (!e.isAfter(s)) {
                    e = e.plusDays(1);
                }
                if (!explicitDate && s.isAfter(now)) {
                    s = s.minusDays(1);
                    e = e.minusDays(1);
                }
                long start = s.atZone(zone).toInstant().toEpochMilli();
                long end = e.atZone(zone).toInstant().toEpochMilli() - 1;
                return new Range(start, end, label(start, end));
            }

            // 只有一个时间点：默认从该时刻到当天结束
            LocalDateTime s = LocalDateTime.of(baseDate, startTime);
            LocalDateTime e = LocalDateTime.of(baseDate, LocalTime.of(23, 59, 59, 999_000_000));
            if (!explicitDate && s.isAfter(now)) {
                s = s.minusDays(1);
                e = e.minusDays(1);
            }
            long start = s.atZone(zone).toInstant().toEpochMilli();
            long end = e.atZone(zone).toInstant().toEpochMilli();
            return new Range(start, end, label(start, end));
        }

        // 7) 只有时段（如「昨天上午」「今天下午」）
        if (period != null) {
            int[] ph = periodHours(period);
            LocalDateTime s = LocalDateTime.of(baseDate, LocalTime.of(ph[0], 0));
            LocalDateTime e = LocalDateTime.of(baseDate, LocalTime.of(0, 0)).plusDays(1).minusNanos(1);
            if (ph[1] < 24) {
                e = LocalDateTime.of(baseDate, LocalTime.of(ph[1], 0)).minusNanos(1);
                if (ph[1] == 0) {
                    e = LocalDateTime.of(baseDate.plusDays(1), LocalTime.of(0, 0)).minusNanos(1);
                }
            }
            long start = s.atZone(zone).toInstant().toEpochMilli();
            long end = e.atZone(zone).toInstant().toEpochMilli();
            return new Range(start, end, label(start, end));
        }

        // 8) 只有日期（整天）
        if (explicitDate) {
            return wholeRange(baseDate, baseDate, zone);
        }
        return null;
    }

    private static final class TimeToken {
        String period;
        int hour;
        int minute;
    }

    private static int adjustHour(TimeToken t) {
        int h = t.hour;
        String p = t.period == null ? "" : t.period;
        if ("下午".equals(p) || "晚上".equals(p) || "傍晚".equals(p) || "夜里".equals(p)
                || "深夜".equals(p) || "半夜".equals(p)) {
            if (h == 12) {
                h = 0;
            } else if (h < 12) {
                h += 12;
            }
        } else if ("中午".equals(p)) {
            if (h >= 1 && h <= 5) {
                h += 12;
            }
        } else if ("凌晨".equals(p) || "早上".equals(p) || "早晨".equals(p) || "上午".equals(p)) {
            if (h == 12) {
                h = 0;
            }
        }
        if (h > 23) {
            h = 23;
        }
        return h;
    }

    private static int[] periodHours(String period) {
        switch (period) {
            case "凌晨":
                return new int[]{0, 6};
            case "早上":
            case "早晨":
                return new int[]{5, 9};
            case "上午":
                return new int[]{6, 12};
            case "中午":
                return new int[]{11, 14};
            case "下午":
                return new int[]{12, 18};
            case "傍晚":
                return new int[]{17, 20};
            case "晚上":
                return new int[]{18, 24};
            case "夜里":
                return new int[]{20, 24};
            case "深夜":
            case "半夜":
                return new int[]{22, 24};
            default:
                return new int[]{0, 24};
        }
    }

    private static Range wholeRange(LocalDate startDate, LocalDate endDate, ZoneId zone) {
        long start = startDate.atStartOfDay(zone).toInstant().toEpochMilli();
        long end = endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
        return new Range(start, end, label(start, end));
    }

    private static String label(long start, long end) {
        return LABEL_FMT.format(Instant.ofEpochMilli(start)) + " ~ "
                + LABEL_FMT.format(Instant.ofEpochMilli(end));
    }

    private static LocalDate safeDate(int year, int month, int day) {
        try {
            return LocalDate.of(year, month, day);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String normalize(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '０' && c <= '９') {
                c = (char) ('0' + (c - '０'));
            } else if (c == '：') {
                c = ':';
            } else if (c == '　' || c == '\u2005' || c == '\u00a0') {
                c = ' ';
            }
            if (Character.isWhitespace(c)) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static int num(String s) {
        if (s == null) {
            return 0;
        }
        s = s.trim();
        if (s.isEmpty()) {
            return 0;
        }
        boolean allDigit = true;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                allDigit = false;
                break;
            }
        }
        if (allDigit) {
            try {
                return Integer.parseInt(s);
            } catch (Throwable t) {
                return 0;
            }
        }
        return cnNum(s);
    }

    private static double numDouble(String s) {
        if (s == null) {
            return 0;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (Throwable ignored) {
        }
        return cnNum(s.trim());
    }

    /** 中文数字转 int：一~九十九、一百以内够用 */
    private static int cnNum(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int total = 0;
        int cur = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int d = -1;
            switch (c) {
                case '零': d = 0; break;
                case '一': d = 1; break;
                case '二':
                case '两': d = 2; break;
                case '三': d = 3; break;
                case '四': d = 4; break;
                case '五': d = 5; break;
                case '六': d = 6; break;
                case '七': d = 7; break;
                case '八': d = 8; break;
                case '九': d = 9; break;
                case '十':
                    if (cur == 0) {
                        cur = 10;
                    } else {
                        total += cur * 10;
                        cur = 0;
                    }
                    continue;
                case '百':
                    total += (cur == 0 ? 1 : cur) * 100;
                    cur = 0;
                    continue;
                default:
                    continue;
            }
            if (d >= 0) {
                cur = cur * 10 + d;
                if (cur >= 10 && (i + 1 >= s.length() || "十百".indexOf(s.charAt(i + 1)) < 0)) {
                    total += cur;
                    cur = 0;
                }
            }
        }
        return total + cur;
    }
}
