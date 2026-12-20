package me.hyunseob.droidpod.calls;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resolve an explicit local date/time string for scheduled outbound dials. */
public final class DialScheduleTime {
    private static final Pattern CLOCK = Pattern.compile(
            "(上午|下午|晚上|中午|凌晨)?\\s*(\\d{1,2})\\s*(?::|点|时)(?:\\s*(\\d{1,2})\\s*分?(?:\\s*(?::\\s*(\\d{1,2})\\s*秒?|(\\d{1,2})\\s*秒))?)?");
    private static final Pattern DATE =
            Pattern.compile("(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})日?");

    private DialScheduleTime() {}

    public static ZonedDateTime resolve(String text, ZonedDateTime now) {
        if (text == null) return null;
        String input = text.trim();
        Matcher match = CLOCK.matcher(input);
        if (!match.find()) return null;
        Integer hour = parseInt(match.group(2));
        if (hour == null || hour < 0 || hour > 23) return null;
        int minute = 0;
        String minGroup = match.group(3);
        if (minGroup != null && !minGroup.isEmpty()) {
            Integer m = parseInt(minGroup);
            if (m == null || m < 0 || m > 59) return null;
            minute = m;
        }
        int second = 0;
        String secGroup = match.group(4) != null ? match.group(4) : match.group(5);
        if (secGroup != null && !secGroup.isEmpty()) {
            Integer s = parseInt(secGroup);
            if (s == null || s < 0 || s > 59) return null;
            second = s;
        }
        String period = match.group(1) == null ? "" : match.group(1);
        if (!period.isEmpty() && (hour < 1 || hour > 12)) return null;
        if ("下午".equals(period) || "晚上".equals(period) || "中午".equals(period)) {
            if (hour < 12) hour += 12;
        }
        if ("上午".equals(period) || "凌晨".equals(period)) {
            if (hour == 12) hour = 0;
        }
        Matcher explicit = DATE.matcher(input);
        LocalDate day;
        try {
            if (explicit.find()) {
                day = LocalDate.of(
                        Integer.parseInt(explicit.group(1)),
                        Integer.parseInt(explicit.group(2)),
                        Integer.parseInt(explicit.group(3)));
            } else if (input.contains("后天")) {
                day = now.toLocalDate().plusDays(2);
            } else if (input.contains("明天")) {
                day = now.toLocalDate().plusDays(1);
            } else {
                day = now.toLocalDate();
            }
        } catch (Exception e) {
            return null;
        }
        LocalDateTime local = LocalDateTime.of(day, java.time.LocalTime.of(hour, minute, second));
        ZoneId zone = now.getZone();
        if (zone.getRules().getValidOffsets(local).size() != 1) return null;
        ZonedDateTime result = ZonedDateTime.ofStrict(local, zone.getRules().getValidOffsets(local).get(0), zone);
        return result.toInstant().isAfter(now.toInstant()) ? result : null;
    }

    public static long resolveEpochMs(String text, ZoneId zone) {
        ZonedDateTime now = ZonedDateTime.now(zone);
        ZonedDateTime t = resolve(text, now);
        return t == null ? -1L : t.toInstant().toEpochMilli();
    }

    public static String label(ZonedDateTime time) {
        return time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
    }

    private static Integer parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}