package dev.sqp.sql;

import dev.sqp.meta.WeekStart;
import dev.sqp.model.Literal;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;

/**
 * 相对时间求值。实现 {@code docs/semantics.md §1.3–1.5} 规定的算法。
 *
 * <p>三步，顺序不可换：求锚点瞬间 → 在本地日历上加减 duration → 按字段类型收敛。
 *
 * <p><b>第二步必须在本地日历上做，不是在 UTC 上加秒数。</b>夏令时切换那天，
 * 「本地日历加一天」和「加 86400 秒」相差一小时。按秒数算会让那一天的数据错位，
 * 且一年只出现两天，极难被发现。
 *
 * <p>年月加减的钳位由 {@link Period} 保证：{@code 2026-03-31 − P1M = 2026-02-28}。
 * 混合 duration 先大后小：{@code P1M15D} 是先加 1 个月（含钳位）再加 15 天。
 */
public final class RelativeTimeEvaluator {

    private RelativeTimeEvaluator() {}

    /** 求值到本地日期。 */
    public static LocalDate toDate(Literal.Relative r, WeekStart weekStart) {
        return evaluate(r, weekStart).toLocalDate();
    }

    public static ZonedDateTime evaluate(Literal.Relative r, WeekStart weekStart) {
        ZoneId zone = ZoneId.of(r.tz());
        return applyDuration(anchor(r.anchor(), zone, weekStart), r.expr());
    }

    /** 第一步：在 tz 的本地日历上求锚点瞬间。 */
    public static ZonedDateTime anchor(String anchor, ZoneId zone, WeekStart weekStart) {
        ZonedDateTime now = ZonedDateTime.now(zone);
        if (anchor == null || anchor.equals("now")) return now;
        ZonedDateTime midnight = now.truncatedTo(ChronoUnit.DAYS);
        return switch (anchor) {
            case "today" -> midnight;
            case "weekStart" -> midnight.with(TemporalAdjusters.previousOrSame(
                    weekStart == WeekStart.SUNDAY ? DayOfWeek.SUNDAY : DayOfWeek.MONDAY));
            case "monthStart" -> midnight.withDayOfMonth(1);
            case "quarterStart" -> midnight.withDayOfMonth(1)
                    .withMonth(((midnight.getMonthValue() - 1) / 3) * 3 + 1);
            case "yearStart" -> midnight.withDayOfYear(1);
            default -> throw new IllegalArgumentException("unknown anchor: " + anchor);
        };
    }

    /**
     * 第二步：在本地日历上加减 ISO-8601 duration。
     *
     * <p>先 {@link Period}（年月周日，带钳位）后 {@link Duration}（时分秒）——
     * 顺序反过来结果不同，所以必须写死。
     */
    public static ZonedDateTime applyDuration(ZonedDateTime base, String expr) {
        boolean negate = expr.startsWith("-");
        String s = negate ? expr.substring(1) : expr;

        int t = s.indexOf('T');
        String datePart = t < 0 ? s : s.substring(0, t);
        String timePart = t < 0 ? null : "P" + s.substring(t);

        ZonedDateTime out = base;
        if (datePart.length() > 1) {           // 不只是一个 "P"
            Period p = Period.parse(datePart);
            out = negate ? out.minus(p) : out.plus(p);
        }
        if (timePart != null) {
            Duration d = Duration.parse(timePart);
            out = negate ? out.minus(d) : out.plus(d);
        }
        return out;
    }
}
