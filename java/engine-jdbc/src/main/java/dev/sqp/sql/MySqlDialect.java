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
                    Capability.COMPARE_PERIOD,        CapabilitySupport.NATIVE,
                    Capability.TIME_FILL,             CapabilitySupport.UNSUPPORTED)),
            new EnumMap<>(Map.of(
                    Fn.JSON_EXTRACT, CapabilitySupport.NATIVE,
                    Fn.CONCAT,       CapabilitySupport.NATIVE,
                    Fn.SUBSTRING,    CapabilitySupport.NATIVE,
                    Fn.LOWER,        CapabilitySupport.NATIVE,
                    Fn.UPPER,        CapabilitySupport.NATIVE,
                    Fn.COALESCE,     CapabilitySupport.NATIVE,
                    // 唯一的 unsupported，而且刻意【不是】emulated：
                    // SUBSTRING_INDEX 那套凑法在越界时给最后一段，
                    // 而 split_part 给空串 —— 不等价的近似实现正是本协议要挡的东西。
                    // 需要它的模型请用 expr.bindings 把自己显式标成 MySQL 绑定的。
                    Fn.SPLIT_PART,   CapabilitySupport.UNSUPPORTED)),
            List.of(new HintSpec("maxExecutionMs", "int", 100L, 300_000L,
                    List.of(), "ms", "单条 SQL 最长执行时间")));

    @Override public String family() { return "mysql"; }
    @Override public EngineSpec engineSpec() { return SPEC; }

    @Override public String quote(String id) { return "`" + id.replace("`", "``") + "`"; }

    @Override
    public String shift(String col, String iso, boolean forward) {
        String out = col;
        for (Durations.Step s : Durations.steps(iso, !forward)) {
            String unit = switch (s.unit()) {
                case MONTHS  -> "MONTH";
                case DAYS    -> "DAY";
                case SECONDS -> "SECOND";
            };
            // 负量直接写进 INTERVAL —— MySQL 接受 INTERVAL -1 MONTH
            out = "DATE_ADD(" + out + ", INTERVAL " + s.amount() + " " + unit + ")";
        }
        return out;
    }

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

    /**
     * MySQL 的星期基准有<b>两个</b>，而且都不是协议要的那个。
     *
     * <p>{@code DAYOFWEEK()} 是周日 = 1，{@code WEEKDAY()} 是周一 = 0。
     * 协议承诺 ISO：周一 = 1。所以走 {@code WEEKDAY() + 1} ——
     * 这个 +1 不是凑数，是把引擎基准翻译成协议基准。
     * 直觉上更该用的那个（名字里就带 DAYOFWEEK）恰恰是错的。
     */
    @Override
    public String datePart(String col, DatePart part) {
        return switch (part) {
            case HOUR_OF_DAY      -> "HOUR(" + col + ")";
            case DAY_OF_WEEK      -> "(WEEKDAY(" + col + ") + 1)";
            case DAY_OF_MONTH     -> "DAYOFMONTH(" + col + ")";
            case DAY_OF_YEAR      -> "DAYOFYEAR(" + col + ")";
            case MONTH_OF_YEAR    -> "MONTH(" + col + ")";
            case QUARTER_OF_YEAR  -> "QUARTER(" + col + ")";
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
        long offset = OffsetCursors.decode(page.cursor(), family());
        if (offset > 0) { sb.append(" OFFSET ?"); params.add(offset); }
        return sb.toString();
    }

    @Override
    public String nextCursor(Page page, long returnedRows) {
        return OffsetCursors.next(page, returnedRows, family());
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
     * 中性函数 → MySQL。
     *
     * <p>两处值得记：{@code JSON_EXTRACT} 返回的是 JSON 值（字符串会带引号），
     * 而闭集约定 {@code jsonExtract} 一律产出<b>去引号的字符串</b>，
     * 所以这里必须套一层 {@code JSON_UNQUOTE} —— 少了它，
     * 结果列里每个值都多两个引号，而 SQL 完全合法、执行完全成功。
     *
     * <p>{@code CONCAT} 在 MySQL 里遇 NULL 返回 NULL，正好是闭集约定的语义；
     * Postgres 的同名函数<b>不是</b>（它忽略 NULL），那边只能用 {@code ||}。
     * 同名不同义，是这类翻译最容易踩的坑。
     */
    @Override
    public String function(Fn fn, List<FnArg> args) {
        return switch (fn) {
            case JSON_EXTRACT -> "JSON_UNQUOTE(JSON_EXTRACT(" + args.get(0).sql() + ", "
                    + args.get(1).sql() + "))";
            case CONCAT -> "CONCAT(" + FnArg.joined(args) + ")";
            case SUBSTRING -> "SUBSTRING(" + FnArg.joined(args) + ")";
            case LOWER -> "LOWER(" + args.get(0).sql() + ")";
            case UPPER -> "UPPER(" + args.get(0).sql() + ")";
            case COALESCE -> "COALESCE(" + FnArg.joined(args) + ")";
            case SPLIT_PART -> throw new UnsupportedOperationException(
                    "MySQL declares splitPart unsupported; the model should not have loaded. "
                    + "This means the engine profile and this implementation have drifted.");
        };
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

}
