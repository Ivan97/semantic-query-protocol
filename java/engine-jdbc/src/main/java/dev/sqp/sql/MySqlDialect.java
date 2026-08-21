package dev.sqp.sql;

import dev.sqp.meta.*;
import dev.sqp.model.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * MySQL 8 方言。
 *
 * <p>两处能力差异值得注意：
 * <ul>
 *   <li>没有原生 {@code NULLS FIRST/LAST} —— 声明为 {@code emulated}，
 *       用 {@code ISNULL(expr)} 作为前导排序键模拟，语义等价</li>
 *   <li>没有同环比与时间补齐的原生支持 —— 声明为 {@code unsupported}，
 *       校验期就会拒绝，SqlBuilder 永远见不到</li>
 * </ul>
 */
public final class MySqlDialect implements Dialect {

    private static final EngineSpec SPEC = new EngineSpec("mysql",
            new EnumMap<>(Map.of(
                    Capability.NULLS_ORDERING,        CapabilitySupport.EMULATED,
                    Capability.CASE_INSENSITIVE_MATCH, CapabilitySupport.NATIVE,
                    Capability.FILTERED_MEASURE,      CapabilitySupport.NATIVE,
                    Capability.SCOPE_ALL,             CapabilitySupport.NATIVE,
                    Capability.OR_PREDICATE,          CapabilitySupport.NATIVE,
                    Capability.NOT_PREDICATE,         CapabilitySupport.NATIVE,
                    Capability.CURSOR_PAGINATION,     CapabilitySupport.NATIVE,
                    Capability.COMPARE_PERIOD,        CapabilitySupport.UNSUPPORTED,
                    Capability.TIME_FILL,             CapabilitySupport.UNSUPPORTED)),
            List.of(new HintSpec("maxExecutionMs", "int", 100L, 300_000L,
                    List.of(), "ms", "单条 SQL 最长执行时间")));

    @Override public String family() { return "mysql"; }
    @Override public EngineSpec engineSpec() { return SPEC; }

    @Override public String quote(String id) { return "`" + id.replace("`", "``") + "`"; }

    @Override
    public String truncate(String col, Granularity g, WeekStart weekStart) {
        return switch (g) {
            case HOUR    -> "DATE_FORMAT(" + col + ", '%Y-%m-%d %H:00:00')";
            case DAY     -> "DATE(" + col + ")";
            // 周起始由模型决定 —— MySQL 的 WEEKDAY 以周一为 0
            case WEEK    -> weekStart == WeekStart.SUNDAY
                    ? "DATE_SUB(DATE(" + col + "), INTERVAL DAYOFWEEK(" + col + ") - 1 DAY)"
                    : "DATE_SUB(DATE(" + col + "), INTERVAL WEEKDAY(" + col + ") DAY)";
            case MONTH   -> "DATE_FORMAT(" + col + ", '%Y-%m-01')";
            case QUARTER -> "MAKEDATE(YEAR(" + col + "), 1) + INTERVAL (QUARTER(" + col + ") - 1) QUARTER";
            case YEAR    -> "DATE_FORMAT(" + col + ", '%Y-01-01')";
        };
    }

    @Override
    public String aggregate(Agg agg, String expr) {
        return switch (agg) {
            case SUM -> "SUM(" + expr + ")";
            case AVG -> "AVG(" + expr + ")";
            case MIN -> "MIN(" + expr + ")";
            case MAX -> "MAX(" + expr + ")";
            case COUNT -> "COUNT(" + expr + ")";
            case COUNT_DISTINCT -> "COUNT(DISTINCT " + expr + ")";
        };
    }

    /** NULLS FIRST/LAST 的等价模拟：用 ISNULL 作前导排序键。 */
    @Override
    public String orderTerm(String expr, SortDirection dir, NullOrder nulls) {
        String d = dir == SortDirection.DESC ? "DESC" : "ASC";
        if (nulls == null) return expr + " " + d;
        String nullsFirst = nulls == NullOrder.FIRST ? "DESC" : "ASC";
        return "ISNULL(" + expr + ") " + nullsFirst + ", " + expr + " " + d;
    }

    @Override
    public String pagination(Page page, List<Object> params) {
        if (page.limit() <= 0 && page.cursor() == null) return "";
        StringBuilder sb = new StringBuilder("LIMIT ?");
        params.add(page.limit() > 0 ? page.limit() : 1000L);
        long offset = Cursors.decodeOffset(page.cursor());
        if (offset > 0) { sb.append(" OFFSET ?"); params.add(offset); }
        return sb.toString();
    }

    /**
     * 满页才给下一页游标。
     *
     * <p>不足一页说明已经到底 —— 此时仍然发个游标出去，会让调用方多打一次
     * 必然为空的请求，而「空结果」和「到底了」在调用方看来是分不开的。
     */
    @Override
    public String nextCursor(Page page, long returnedRows) {
        if (page == null || page.limit() <= 0 || returnedRows < page.limit()) return null;
        return Cursors.encodeOffset(Cursors.decodeOffset(page.cursor()) + page.limit());
    }

    /**
     * MySQL 没有「前置语句」这种东西 —— 提示是 SELECT 语句的内部成分。
     * 见 {@link #selectHints}。
     */
    @Override
    public String preamble(Map<String, HintValue> hints) {
        return "";
    }

    /**
     * 中立名 {@code maxExecutionMs} → MySQL 原生的优化器提示。
     *
     * <p>位置很要紧：必须紧跟 {@code SELECT}。放在语句之前 MySQL 只当它是注释，
     * 语句照跑、结果照对、超时限制悄悄不生效。
     */
    @Override
    public String selectHints(Map<String, HintValue> hints) {
        HintValue v = hints.get("maxExecutionMs");
        return v instanceof HintValue.Int64(long v1) ? "/*+ MAX_EXECUTION_TIME(" + v1 + ") */ " : "";
    }

    /**
     * 分区值格式化。
     *
     * <p>这里曾经直接返回原始日期串、无视 {@link PartitionKey#format()} ——
     * 于是 {@code ds = '2026-01-05'} 打在存着 {@code '20260105'} 的列上，
     * 静默返回空集。SQL 文本里那个位置只是 {@code ?}，字符串断言看不见它。
     * 现在与其他方言共用 {@link PartitionValues}：同一份声明只有一份实现。
     */
    @Override
    public Object formatPartitionValue(PartitionKey key, Literal value) {
        return PartitionValues.format(key, value, WeekStart.MONDAY);
    }

    /** 游标编解码由方言自己负责 —— 这正是游标相对 offset 的适配优势。 */
    static final class Cursors {
        /**
         * 解不出来就<b>报错</b>，不要当成 0。
         *
         * <p>返回 0 意味着「回到第一页」，而调用方以为自己在翻第 51 页 ——
         * 翻页循环要么无限重复第一页，要么静默漏掉中间所有行。
         * 换引擎、串了两个方言的游标、游标被截断，都会走到这里。
         *
         * <p>这是 HANDOFF §7 里那条「{@code fromWire(x)} 返回 null 的 API 形状
         * 天然诱导静默降级」的同一个形状 —— 只不过这次的默认值是 0 而不是 null。
         */
        static long decodeOffset(String cursor) {
            if (cursor == null || cursor.isBlank()) return 0;
            String s;
            try {
                s = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("游标无法解码，不是合法的 base64url: " + cursor, e);
            }
            if (!s.startsWith("o=")) {
                // 很可能是别的方言签发的游标 —— 游标对调用方不透明，
                // 但对签发它的方言必须是可识别的
                throw new IllegalArgumentException("游标不是 mysql 方言签发的: " + cursor);
            }
            long offset;
            try {
                offset = Long.parseLong(s.substring(2));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("游标里的偏移量不是整数: " + cursor, e);
            }
            if (offset < 0) {
                throw new IllegalArgumentException("游标里的偏移量为负: " + offset);
            }
            return offset;
        }
        static String encodeOffset(long offset) {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(("o=" + offset).getBytes(StandardCharsets.UTF_8));
        }
    }
}
