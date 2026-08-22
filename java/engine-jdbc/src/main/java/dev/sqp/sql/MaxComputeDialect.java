package dev.sqp.sql;

import dev.sqp.meta.*;
import dev.sqp.model.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * MaxComputeQ（ODPS）方言。
 *
 * <p>这个实现存在的意义，是验证前面几轮做出的三条声明真的说得通：
 * <ol>
 *   <li><b>能力差异说出来</b> —— 没有 {@code ILIKE}，声明 {@code caseInsensitiveMatch:
 *       unsupported}，校验期直接拒绝，不留到运行时抛
 *       {@code ODPS-0130071: Semantic analysis exception}</li>
 *   <li><b>执行提示管起来</b> —— 中立名 {@code splitSize} 在这里映射成原生的
 *       {@code odps.sql.mapper.split.size}，调用方永远不接触原生名</li>
 *   <li><b>物理细节关起来</b> —— 语义层的 {@code order_time: date} 到物理层是
 *       {@code ds: yyyymmdd 字符串}，转换发生在这里</li>
 * </ol>
 *
 * <p>另有一条：MaxCompute 没有真正的 {@code OFFSET}。协议用不透明游标，
 * 于是这里可以把 instance id 与行偏移编进去 —— <b>如果当初选了 offset，
 * 这一层就适配不上去</b>。
 */
public final class MaxComputeDialect implements Dialect {

    /** 中立语义名 → 引擎原生名。调用方永远不接触右边这一列。 */
    private static final Map<String, String> HINT_NAMES = Map.of(
            "splitSize",  "odps.sql.mapper.split.size",
            "priority",   "odps.instance.priority",
            "engineMode", "odps.sql.session.mode",
            "dryRun",     "odps.sql.dryrun");

    private static final EngineSpec SPEC = new EngineSpec("maxcompute",
            new EnumMap<>(Map.of(
                    Capability.NULLS_ORDERING,        CapabilitySupport.EMULATED,
                    Capability.CASE_INSENSITIVE_MATCH, CapabilitySupport.UNSUPPORTED,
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
                    Fn.SPLIT_PART,   CapabilitySupport.NATIVE)),
            List.of(
                    new HintSpec("splitSize", "int", 64L, 1024L, List.of(), "MB", "map 阶段切分大小"),
                    new HintSpec("priority", "int", 1L, 9L, List.of(), null, "作业优先级"),
                    new HintSpec("engineMode", "string", null, null, List.of("batch", "interactive"), null, "执行模式"),
                    new HintSpec("dryRun", "bool", null, null, List.of(), null, "只编译不执行")));

    @Override public String family() { return "maxcompute"; }
    @Override public EngineSpec engineSpec() { return SPEC; }

    @Override public String quote(String id) { return "`" + id.replace("`", "``") + "`"; }

    @Override
    public String shift(String col, String iso, boolean forward) {
        String out = col;
        for (Durations.Step s : Durations.steps(iso, !forward)) {
            String unit = switch (s.unit()) {
                case MONTHS  -> "mm";
                case DAYS    -> "dd";
                case SECONDS -> "ss";
            };
            out = "DATEADD(" + out + ", " + s.amount() + ", \'" + unit + "\')";
        }
        return out;
    }

    @Override
    public String truncate(String col, Granularity g, WeekStart weekStart) {
        return switch (g) {
            case HOUR    -> "DATETRUNC(" + col + ", 'hh')";
            case DAY     -> "DATETRUNC(" + col + ", 'dd')";
            case WEEK    -> weekStart == WeekStart.SUNDAY
                    ? "DATEADD(DATETRUNC(" + col + ", 'dd'), 1 - WEEKDAY(" + col + ") - 1, 'dd')"
                    : "DATEADD(DATETRUNC(" + col + ", 'dd'), -WEEKDAY(" + col + "), 'dd')";
            case MONTH   -> "DATETRUNC(" + col + ", 'mm')";
            case QUARTER -> "DATETRUNC(DATEADD(" + col + ", -((MONTH(" + col + ") - 1) % 3), 'mm'), 'mm')";
            case YEAR    -> "DATETRUNC(" + col + ", 'yyyy')";
        };
    }

    /**
     * MaxCompute 这一份<b>没有被执行验证过</b>，只有字符串断言 + 人工审。
     *
     * <p>这是仓库明确接受的那个不对称（见 {@code HANDOFF.md §9}）：接一个
     * MaxCompute 集群需要授权与环境，而 MySQL / Postgres 在 Docker 里就能跑。
     * 因此这里刻意只用<b>本文件别处已经在用的函数</b>（{@code WEEKDAY}、
     * {@code MONTH}、{@code DATETRUNC}）加上跨引擎写法都一致的那几个，
     * 尽量少赌没验证过的内建函数。
     *
     * <p>{@code WEEKDAY} 与 MySQL 同为周一 = 0，所以同样 +1 到 ISO 基准。
     * {@code DAY_OF_YEAR} 走 {@code DATEDIFF} 推导而不是赌有没有
     * {@code DAYOFYEAR} 这个内建。
     */
    @Override
    public String datePart(String col, DatePart part) {
        return switch (part) {
            case HOUR_OF_DAY      -> "HOUR(" + col + ")";
            case DAY_OF_WEEK      -> "(WEEKDAY(" + col + ") + 1)";
            case DAY_OF_MONTH     -> "DAYOFMONTH(" + col + ")";
            case DAY_OF_YEAR      -> "(DATEDIFF(" + col + ", DATETRUNC(" + col + ", 'yyyy'), 'dd') + 1)";
            case MONTH_OF_YEAR    -> "MONTH(" + col + ")";
            case QUARTER_OF_YEAR  -> "FLOOR((MONTH(" + col + ") + 2) / 3)";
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

    /** 同样没有原生 NULLS 位置，用 IF(x IS NULL, ...) 作前导键模拟。 */
    @Override
    public String orderTerm(String expr, SortDirection dir, NullOrder nulls) {
        String d = dir == SortDirection.DESC ? "DESC" : "ASC";
        if (nulls == null) return expr + " " + d;
        String lead = nulls == NullOrder.FIRST ? "DESC" : "ASC";
        return "IF(" + expr + " IS NULL, 1, 0) " + lead + ", " + expr + " " + d;
    }

    /**
     * MaxCompute 没有 OFFSET。游标里带的行偏移交给 Tunnel 下载阶段处理，
     * SQL 只出 LIMIT。
     */
    @Override
    public String pagination(Page page, List<Object> params) {
        if (page.limit() <= 0) return "";
        params.add(page.limit());
        return "LIMIT ?";
    }

    /** SETTINGS 前置语句。中立名在这里映射成原生名。 */
    @Override
    public String preamble(Map<String, HintValue> hints) {
        if (hints.isEmpty()) return "";
        List<String> lines = new ArrayList<>();
        for (String neutral : new TreeSet<>(hints.keySet())) {
            String nativeName = HINT_NAMES.get(neutral);
            if (nativeName == null) continue;      // 未映射的忽略，校验期已挡住未声明的
            lines.add("set " + nativeName + "=" + render(hints.get(neutral)) + ";");
        }
        return String.join("\n", lines);
    }

    private static String render(HintValue v) {
        return switch (v) {
            case HintValue.Int64 i -> String.valueOf(i.v());
            case HintValue.Bool b -> String.valueOf(b.v());
            case HintValue.Str s -> s.v();
        };
    }

    /**
     * 中性函数 → MaxCompute。
     *
     * <p>{@code GET_JSON_OBJECT} 直接吃 {@code '$.a.b'} 整串并返回去引号的字符串，
     * 与闭集约定的语义正好吻合，不需要 MySQL 那层 {@code JSON_UNQUOTE}。
     *
     * <p>大小写用 {@code TOLOWER}/{@code TOUPPER} —— 这就是「① 纯语法差异」
     * 那一类：调用方永远写 {@code lower}，名字的分歧在这里消化掉。
     */
    @Override
    public String function(Fn fn, List<FnArg> args) {
        return switch (fn) {
            case JSON_EXTRACT -> "GET_JSON_OBJECT(" + args.get(0).sql() + ", "
                    + args.get(1).sql() + ")";
            case CONCAT -> "CONCAT(" + FnArg.joined(args) + ")";
            case SUBSTRING -> "SUBSTR(" + FnArg.joined(args) + ")";
            case LOWER -> "TOLOWER(" + args.get(0).sql() + ")";
            case UPPER -> "TOUPPER(" + args.get(0).sql() + ")";
            case COALESCE -> "COALESCE(" + FnArg.joined(args) + ")";
            case SPLIT_PART -> "SPLIT_PART(" + FnArg.joined(args) + ")";
        };
    }

    /**
     * 语义层的 date → 物理层的 yyyymmdd 字符串。
     *
     * <p>调用方永远传 {@code {"t":"date","v":"2026-08-20"}}，这里转成 {@code "20260820"}。
     * 物理细节泄漏进语义层，等于把方言差异推给了每个调用方。
     */
    @Override
    public Object formatPartitionValue(PartitionKey key, Literal value) {
        return PartitionValues.format(key, value, WeekStart.MONDAY);
    }

    /** 游标编码 instance id 与行偏移 —— 引擎自己定义，协议只承诺原样传回。 */
    static String encodeCursor(String instanceId, long row) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("i=" + instanceId + ";r=" + row).getBytes(StandardCharsets.UTF_8));
    }
}
