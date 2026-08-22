package dev.sqp.sql;

import dev.sqp.meta.*;
import dev.sqp.model.*;

import java.util.*;

/**
 * PostgreSQL 方言。
 *
 * <p>加它进来不是为了「多支持一种数据库」，是为了让方言层<b>有第二个能真的跑起来
 * 的对照</b>。同一条查询在两个引擎上算出不同结果，翻译 bug 立刻暴露；
 * 只有一个可执行引擎时，这一类问题看不见 —— 而这个仓库已经为「验证手段停在
 * 字符串层面」付过一次代价了。
 *
 * <p>它还打活了两条 MySQL 走不到的路径：
 * <ul>
 *   <li><b>原生 {@code NULLS FIRST/LAST}</b> —— 三态里第一个真正的 {@code native}。
 *       MySQL 那侧是 {@code emulated}，两边跑同一条用例应当给出相同结果，
 *       这才叫「模拟得语义等价」</li>
 *   <li><b>{@code statement_timeout} 是真正的前置语句</b> —— MySQL 的 preamble
 *       恒为空串，那条路一直没被执行过</li>
 * </ul>
 */
public final class PostgresDialect implements Dialect {

    private static final EngineSpec SPEC = new EngineSpec("postgres",
            new EnumMap<>(Map.of(
                    // 这一条是加 Postgres 的主要收获：终于有引擎原生支持它
                    Capability.NULLS_ORDERING,        CapabilitySupport.NATIVE,
                    Capability.CASE_INSENSITIVE_MATCH, CapabilitySupport.NATIVE,
                    Capability.FILTERED_MEASURE,      CapabilitySupport.NATIVE,
                    Capability.SCOPE_ALL,             CapabilitySupport.NATIVE,
                    Capability.OR_PREDICATE,          CapabilitySupport.NATIVE,
                    Capability.NOT_PREDICATE,         CapabilitySupport.NATIVE,
                    Capability.CURSOR_PAGINATION,     CapabilitySupport.NATIVE,
                    Capability.COMPARE_PERIOD,        CapabilitySupport.NATIVE,
                    Capability.TIME_FILL,             CapabilitySupport.UNSUPPORTED)),
            // 闭集里的七个全部原生。splitPart 正是 MySQL 那侧 unsupported 的那一个 ——
            // 有一个引擎有、另一个没有，「函数三态」才有东西可证伪
            new EnumMap<>(Map.of(
                    Fn.JSON_EXTRACT, CapabilitySupport.NATIVE,
                    Fn.CONCAT,       CapabilitySupport.NATIVE,
                    Fn.SUBSTRING,    CapabilitySupport.NATIVE,
                    Fn.LOWER,        CapabilitySupport.NATIVE,
                    Fn.UPPER,        CapabilitySupport.NATIVE,
                    Fn.COALESCE,     CapabilitySupport.NATIVE,
                    Fn.SPLIT_PART,   CapabilitySupport.NATIVE)),
            // 中立名与 MySQL 完全相同 —— 这正是「换引擎不动调用方」的落点：
            // 同一个 maxExecutionMs，一边变成优化器提示，一边变成 SET 语句
            List.of(new HintSpec("maxExecutionMs", "int", 100L, 300_000L,
                    List.of(), "ms", "单条 SQL 最长执行时间")));

    @Override public String family() { return "postgres"; }
    @Override public EngineSpec engineSpec() { return SPEC; }

    /** Postgres 会把未加引号的标识符折成小写，所以一律加引号。 */
    @Override public String quote(String id) { return "\"" + id.replace("\"", "\"\"") + "\""; }

    /**
     * 反斜杠<b>不</b>加倍。
     *
     * <p>{@code standard_conforming_strings=on}（自 9.1 起的默认值）下，
     * 字符串字面量里的反斜杠就是它自己。写成 {@code '\\'} 会变成两个字符，
     * 而 {@code ESCAPE} 只接受单字符 —— 报 {@code 22025 invalid escape string}。
     * 与 MySQL 的答案正好相反。
     */
    @Override
    public String escapeCharLiteral(String ch) {
        return "'" + ch + "'";
    }

    /**
     * 时间截断。
     *
     * <p>{@code date_trunc} 一律返回 timestamp，而语义层声明的类型是 {@code date} ——
     * 不回落成 date 的话，同一个月粒度查询 MySQL 给 {@code 2026-01-01}、
     * Postgres 给 {@code 2026-01-01 00:00:00}。<b>方言应当产出模型声明的那个类型</b>，
     * 而不是把引擎的内部形态泄漏给调用方。HOUR 例外：那个粒度本来就要保留时分。
     */
    @Override
    public String shift(String col, String iso, boolean forward) {
        String out = col;
        for (Durations.Step s : Durations.steps(iso, !forward)) {
            String unit = switch (s.unit()) {
                case MONTHS  -> "month";
                case DAYS    -> "day";
                case SECONDS -> "second";
            };
            // 【逐步加而不是合成一个 interval】：Postgres 的
            // interval \'1 mon 15 day\' 是先月后日，正好与 Java 侧一致 ——
            // 但那是它的内部顺序，不是写法保证的。逐步加把顺序写在明面上。
            out = "(" + out + " + INTERVAL \'" + s.amount() + " " + unit + "\')";
        }
        return out;
    }

    @Override
    public String truncate(String col, Granularity g, WeekStart weekStart) {
        return switch (g) {
            case HOUR    -> "date_trunc('hour', " + col + ")";
            case DAY     -> "date_trunc('day', " + col + ")::date";
            // Postgres 的 date_trunc('week') 恒以周一为界。周日起算要先平移一天再移回来
            case WEEK    -> weekStart == WeekStart.SUNDAY
                    ? "(date_trunc('week', " + col + " + INTERVAL '1 day') - INTERVAL '1 day')::date"
                    : "date_trunc('week', " + col + ")::date";
            case MONTH   -> "date_trunc('month', " + col + ")::date";
            case QUARTER -> "date_trunc('quarter', " + col + ")::date";
            case YEAR    -> "date_trunc('year', " + col + ")::date";
        };
    }

    /**
     * {@code ::int} 不是可选项，{@code ISODOW} 也不是。
     *
     * <p>两处都是「SQL 完全合法、执行完全成功、结果与另一个引擎对不上」：
     *
     * <ul>
     *   <li><b>{@code EXTRACT} 返回 {@code numeric}</b>，而 MySQL 侧返回整数。
     *       不转换的话列类型自述两边不一致，精度自述那一套还会给它数出一个标度来。
     *       与 {@link #truncate} 里那个 {@code ::date} 是同一条原则 ——
     *       <b>方言应当产出协议承诺的类型</b>，而不是把引擎的内部形态泄漏出去。</li>
     *   <li><b>{@code DOW} 是周日 = 0，{@code ISODOW} 才是周一 = 1。</b>
     *       写错了在周一到周六上取值完全相同 —— 只有周日那一天会露馅
     *       （0 对 7）。本仓库的 hotel_visit fixture 里刻意放了两个周日就是为了它。</li>
     * </ul>
     */
    @Override
    public String datePart(String col, DatePart part) {
        String field = switch (part) {
            case HOUR_OF_DAY     -> "HOUR";
            case DAY_OF_WEEK     -> "ISODOW";
            case DAY_OF_MONTH    -> "DAY";
            case DAY_OF_YEAR     -> "DOY";
            case MONTH_OF_YEAR   -> "MONTH";
            case QUARTER_OF_YEAR -> "QUARTER";
        };
        return "EXTRACT(" + field + " FROM " + col + ")::int";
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

    /**
     * 原生 NULLS 位置，不需要模拟。
     *
     * <p>这是能力三态里第一个真正的 {@code native}。它的价值不只是少写几个字符 ——
     * MySQL 那边声明 {@code emulated}，而「模拟得语义等价」这句话此前没有对照物
     * 可以证伪。两个引擎跑同一条用例给出相同结果，那句声明才算被验证过。
     */
    @Override
    public String orderTerm(String expr, SortDirection dir, NullOrder nulls) {
        String d = dir == SortDirection.DESC ? "DESC" : "ASC";
        if (nulls == null) return expr + " " + d;
        return expr + " " + d + (nulls == NullOrder.FIRST ? " NULLS FIRST" : " NULLS LAST");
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
     * 真正的前置语句。
     *
     * <p>Postgres 没有 MySQL 那种写在语句内部的优化器提示，超时是会话级设置。
     * 中立名 {@code maxExecutionMs} 到这里变成 {@code SET statement_timeout} ——
     * 调用方两边写的是同一个名字，这正是「换引擎不动调用方」。
     *
     * <p>值是 {@link HintValue.Int64} 的 long，且已经过 {@code EngineSpec.hint()}
     * 的 min/max 校验，因此内联进语句没有注入面（SET 的参数也无法用占位符）。
     */
    @Override
    public String preamble(Map<String, HintValue> hints) {
        HintValue v = hints.get("maxExecutionMs");
        return v instanceof HintValue.Int64(long ms) ? "SET statement_timeout = " + ms : "";
    }

    /**
     * 中性函数 → Postgres。三处与 MySQL 的答案不一样，每一处都是真踩过的：
     *
     * <ol>
     *   <li><b>{@code CONCAT} 不能用。</b>Postgres 的 {@code concat()}
     *       <b>忽略 NULL</b>（把 NULL 当空串），MySQL 的 {@code CONCAT}
     *       遇 NULL 返回 NULL。闭集约定取后者，所以这里必须用 {@code ||} 操作符。
     *       同名不同义 —— 照着函数名翻译会得到一个合法、成功、<b>结果不同</b>的查询</li>
     *   <li><b>JSON 路径要拆开。</b>{@code jsonb_extract_path_text} 吃的是变长 key 列表，
     *       不是 {@code '$.a.b'} 整串。这就是 {@link FnArg} 要同时带上常量原值的理由</li>
     *   <li><b>{@code ::jsonb} 是显式的。</b>列可能建成 json、jsonb 或 text，
     *       转一次让三种都work，而 jsonb 转 jsonb 本身不花代价</li>
     * </ol>
     */
    @Override
    public String function(Fn fn, List<FnArg> args) {
        return switch (fn) {
            case JSON_EXTRACT -> {
                StringBuilder sb = new StringBuilder("jsonb_extract_path_text((")
                        .append(args.get(0).sql()).append(")::jsonb");
                for (String seg : JsonPath.segments(args.get(1).constString())) {
                    sb.append(", ").append(stringLiteral(seg));
                }
                yield sb.append(")").toString();
            }
            // || 而不是 concat()：见方法注释第 1 条
            case CONCAT -> "(" + FnArg.joined(args, " || ") + ")";
            case SUBSTRING -> "SUBSTR(" + FnArg.joined(args) + ")";
            case LOWER -> "LOWER(" + args.get(0).sql() + ")";
            case UPPER -> "UPPER(" + args.get(0).sql() + ")";
            case COALESCE -> "COALESCE(" + FnArg.joined(args) + ")";
            case SPLIT_PART -> "split_part(" + FnArg.joined(args) + ")";
        };
    }

    /** 反斜杠不加倍，理由同 {@link #escapeCharLiteral}。 */
    @Override
    public String stringLiteral(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    @Override
    public Object formatPartitionValue(PartitionKey key, Literal value) {
        return PartitionValues.format(key, value, WeekStart.MONDAY);
    }
}
