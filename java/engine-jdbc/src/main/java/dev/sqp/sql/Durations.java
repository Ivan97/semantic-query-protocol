package dev.sqp.sql;

import java.time.Duration;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;

/**
 * 把 ISO-8601 时长拆成方言能渲染的几步。
 *
 * <h2>为什么是「月、日、秒」三步，而不是「年、月、周、日、时、分、秒」七步</h2>
 *
 * <p>因为 Java 侧的平移用的是 {@link java.time.Period#plus}，而它<b>不是</b>
 * 逐单位依次加：{@code LocalDate.plus(Period)} 先把年月合成一个总月数加完
 * （带钳位），再加天数。
 *
 * <pre>
 *   2024-01-31 + P1Y1M   Java: 先 +13 个月 → 2025-02-28
 *                        逐步: +1Y → 2025-01-31，再 +1M → 2025-02-28   （这次一样）
 *   2024-01-31 + P1M1D   Java: 先 +1 月 → 2024-02-29，再 +1 天 → 2024-03-01
 *                        逐步: 同上                                     （一样）
 * </pre>
 *
 * <p>两者在多数情况下一致，但<b>「一致」不能靠碰巧</b>：SQL 侧必须按同一个
 * 分组方式加，才能保证平移后的桶标签与 Java 侧算出来的过滤边界对得上。
 * 对不上的后果是当期和上期<b>错开一个桶</b> —— 数字全都有，而且全都是错的。
 *
 * <p>周在这里已经没有了：{@code Period.parse("P1W")} 直接产出 {@code P7D}，
 * 与 {@link RelativeTimeEvaluator#applyDuration} 的行为一致。
 */
public final class Durations {

    /** 一步平移。{@code months} / {@code days} / {@code seconds} 三者之一。 */
    public record Step(long amount, Unit unit) {}

    public enum Unit { MONTHS, DAYS, SECONDS }

    private Durations() {}

    /**
     * 拆成有序的几步 —— <b>顺序就是必须施加的顺序</b>：先月，再日，最后秒。
     *
     * @param iso    ISO-8601 时长，可带前导负号
     * @param negate 再整体取反（上期过滤要往回平移）
     * @return 量为 0 的步会被略去；整个时长为零时返回空列表
     */
    public static List<Step> steps(String iso, boolean negate) {
        boolean neg = iso.startsWith("-") != negate;
        String s = iso.startsWith("-") ? iso.substring(1) : iso;

        int t = s.indexOf('T');
        String datePart = t < 0 ? s : s.substring(0, t);
        String timePart = t < 0 ? null : "P" + s.substring(t);

        long months = 0;
        long days = 0;
        if (datePart.length() > 1) {
            Period p = Period.parse(datePart);
            months = p.toTotalMonths();     // 年月合成总月数 —— 与 Period.plus 同一口径
            days = p.getDays();
        }
        long seconds = timePart == null ? 0 : Duration.parse(timePart).getSeconds();

        int sign = neg ? -1 : 1;
        List<Step> out = new ArrayList<>();
        if (months != 0) out.add(new Step(sign * months, Unit.MONTHS));
        if (days != 0) out.add(new Step(sign * days, Unit.DAYS));
        if (seconds != 0) out.add(new Step(sign * seconds, Unit.SECONDS));
        return out;
    }
}
