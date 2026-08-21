package dev.sqp.json;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sqp.model.*;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.Violations;

import java.time.ZoneId;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 规范形式（Canonical JSON）读取器。
 *
 * <p>刻意工作在 JsonNode 树上，而不是用注解驱动的反序列化，原因有三：
 * <ol>
 *   <li>需要为每一处错误给出精确的 JSON Pointer —— 抛异常的反序列化器做不到</li>
 *   <li>需要一次收集全部问题，而不是首个即失败</li>
 *   <li>需要严格模式：未知字段必须报错。拼错一个字段名而被静默忽略，
 *       意味着某个过滤条件根本没生效，而结果看上去完全正常 ——
 *       这在分析接口上比直接报错危险得多</li>
 * </ol>
 *
 * <p>读取器只负责「能不能构造出结构合法的 DTO」；字段是否存在、运算符是否
 * 被允许这类需要模型元数据的判断，属于 {@link dev.sqp.validate.QueryValidator}。
 */
public final class QueryReader {

    private static final Set<String> K_QUERY  = Set.of("model","select","where","orderBy","page","context","options");
    private static final Set<String> K_DIM    = Set.of("kind","field","granularity","datePart","fill","as");
    private static final Set<String> K_MEA    = Set.of("kind","measure","agg","where","compare","scope","as");
    private static final Set<String> K_ORDER  = Set.of("ref","direction","nulls");
    private static final Set<String> K_PAGE   = Set.of("limit","cursor");
    private static final Set<String> K_CTX    = Set.of("tenant","actor","purpose");
    private static final Set<String> K_OPTS   = Set.of("waitMs","timeoutMs","maxBytesScanned","hints");
    private static final Set<String> K_LIT    = Set.of("t","v","anchor","tz");
    private static final Set<String> K_FILL   = Set.of("mode","range");
    private static final Set<String> K_CMP    = Set.of("offset","forward","output");
    private static final Set<String> K_LOGIC  = Set.of("type","operands");
    private static final Set<String> K_NOT    = Set.of("type","operand");
    private static final Set<String> K_COMPARE= Set.of("type","field","value");
    private static final Set<String> K_INLIST = Set.of("type","field","values");
    private static final Set<String> K_BETWEEN= Set.of("type","field","lower","upper","lowerInclusive","upperInclusive");
    private static final Set<String> K_NULLCK = Set.of("type","field");
    private static final Set<String> K_TEXT   = Set.of("type","field","pattern","escape","ignoreCase");
    private static final Set<String> K_EXT    = Set.of("type","field","args");

    /** ISO-8601 duration，允许前导负号（例如 {@code -P7D}）。 */
    private static final Pattern DURATION = Pattern.compile(
            "^-?P(?!$)(\\d+Y)?(\\d+M)?(\\d+W)?(\\d+D)?(T(?!$)(\\d+H)?(\\d+M)?(\\d+(\\.\\d+)?S)?)?$");

    /** 相对时间锚点。封闭集合 —— 锚点决定了「相对于什么」，含糊不得。 */
    private static final Set<String> ANCHORS = Set.of(
            "now", "today", "weekStart", "monthStart", "quarterStart", "yearStart");

    private final Violations v;

    public QueryReader(Violations v) { this.v = v; }

    // ------------------------------------------------------------------ query

    public Query read(JsonNode root) {
        if (root == null || !root.isObject()) {
            v.add(ErrorCode.UNKNOWN_FIELD, Ptr.ROOT, "Request body must be a JSON object.");
            return null;
        }
        strict(root, Ptr.ROOT, K_QUERY);

        String model = str(root, "model", "");

        List<Projection> select = new ArrayList<>();
        JsonNode sel = root.get("select");
        if (sel != null && sel.isArray()) {
            for (int i = 0; i < sel.size(); i++) {
                Projection p = readProjection(sel.get(i), Ptr.idx(Ptr.key(Ptr.ROOT, "select"), i));
                if (p != null) select.add(p);
            }
        }

        Predicate where = root.has("where") && !root.get("where").isNull()
                ? readPredicate(root.get("where"), Ptr.key(Ptr.ROOT, "where"))
                : null;

        List<OrderBy> orderBy = new ArrayList<>();
        JsonNode ob = root.get("orderBy");
        if (ob != null && ob.isArray()) {
            for (int i = 0; i < ob.size(); i++) {
                OrderBy o = readOrderBy(ob.get(i), Ptr.idx(Ptr.key(Ptr.ROOT, "orderBy"), i));
                if (o != null) orderBy.add(o);
            }
        }

        Page page = Page.UNSET;
        if (root.has("page") && root.get("page").isObject()) {
            JsonNode p = root.get("page");
            strict(p, Ptr.key(Ptr.ROOT, "page"), K_PAGE);
            page = new Page(lng(p, "limit", 0L), str(p, "cursor", null));
        }

        RequestContext ctx = null;
        if (root.has("context") && root.get("context").isObject()) {
            JsonNode c = root.get("context");
            strict(c, Ptr.key(Ptr.ROOT, "context"), K_CTX);
            ctx = new RequestContext(str(c, "tenant", null), str(c, "actor", null), str(c, "purpose", null));
        }

        QueryOptions opts = QueryOptions.UNSET;
        if (root.has("options") && root.get("options").isObject()) {
            JsonNode o = root.get("options");
            strict(o, Ptr.key(Ptr.ROOT, "options"), K_OPTS);
            Map<String, HintValue> hints = new LinkedHashMap<>();
            JsonNode hn = o.get("hints");
            if (hn != null && hn.isObject()) {
                String hp = Ptr.key(Ptr.key(Ptr.ROOT, "options"), "hints");
                Iterator<String> it = hn.fieldNames();
                while (it.hasNext()) {
                    String k = it.next();
                    JsonNode val = hn.get(k);
                    HintValue hv = null;
                    if (val.isIntegralNumber()) hv = new HintValue.Int64(val.asLong());
                    else if (val.isBoolean())   hv = new HintValue.Bool(val.asBoolean());
                    else if (val.isTextual())   hv = new HintValue.Str(val.asText());
                    else v.add(ErrorCode.HINT_TYPE_MISMATCH, Ptr.key(hp, k),
                               "Hint value must be an integer, boolean or string.");
                    if (hv != null) hints.put(k, hv);
                }
            }
            opts = new QueryOptions(lng(o, "waitMs", 0L), lng(o, "timeoutMs", 0L),
                                    lng(o, "maxBytesScanned", 0L), hints);
        }

        return new Query(model, select, where, orderBy, page, ctx, opts);
    }

    // ------------------------------------------------------------- projection

    private Projection readProjection(JsonNode n, String ptr) {
        if (n == null || !n.isObject()) {
            v.add(ErrorCode.PROJECTION_KIND_MISSING, Ptr.key(ptr, "kind"), "Projection must be an object.");
            return null;
        }
        String kind = str(n, "kind", null);
        if ("dimension".equals(kind)) {
            strict(n, ptr, K_DIM);
            String field = str(n, "field", "");
            return new Projection.Dimension(
                    field,
                    enumOf(n, "granularity", ptr, Granularity::fromWire, wires(Granularity.values())),
                    enumOf(n, "datePart", ptr, DatePart::fromWire, wires(DatePart.values())),
                    readFill(n.get("fill"), Ptr.key(ptr, "fill")),
                    str(n, "as", field));
        }
        if ("measure".equals(kind)) {
            strict(n, ptr, K_MEA);
            String measure = str(n, "measure", "");
            Predicate w = n.has("where") && !n.get("where").isNull()
                    ? readPredicate(n.get("where"), Ptr.key(ptr, "where")) : null;
            return new Projection.Measure(
                    measure,
                    enumOf(n, "agg", ptr, Agg::fromWire, wires(Agg.values())),
                    w,
                    readCompare(n.get("compare"), Ptr.key(ptr, "compare")),
                    enumOf(n, "scope", ptr, Scope::fromWire, wires(Scope.values())),
                    str(n, "as", measure));
        }
        v.add(ErrorCode.PROJECTION_KIND_MISSING, Ptr.key(ptr, "kind"),
              "Projection kind must be \"dimension\" or \"measure\".");
        return null;
    }

    private Fill readFill(JsonNode n, String ptr) {
        if (n == null || !n.isObject()) return null;
        strict(n, ptr, K_FILL);
        FillMode m = enumOf(n, "mode", ptr, FillMode::fromWire, wires(FillMode.values()));
        // range 走 enumOf：未知取值报 ENUM_VALUE_UNKNOWN，绝不静默当成默认值。
        // 键缺失才落到 QUERY_BOUNDS
        FillRange r = n.has("range")
                ? enumOf(n, "range", ptr, FillRange::fromWire, wires(FillRange.values()))
                : FillRange.QUERY_BOUNDS;
        return m == null ? null : new Fill(m, r);
    }

    private Compare readCompare(JsonNode n, String ptr) {
        if (n == null || !n.isObject()) return null;
        strict(n, ptr, K_CMP);
        String offset = str(n, "offset", null);
        CompareOutput out = enumOf(n, "output", ptr, CompareOutput::fromWire, wires(CompareOutput.values()));
        if (offset == null) return null;
        if (!DURATION.matcher(offset).matches()) {
            v.add(ErrorCode.DURATION_MALFORMED, Ptr.key(ptr, "offset"),
                  "compare.offset must be an ISO-8601 duration (e.g. \"P1Y\"), got \"" + offset + "\".");
            return null;
        }
        return new Compare(offset, bool(n, "forward", false), out);
    }

    private OrderBy readOrderBy(JsonNode n, String ptr) {
        if (n == null || !n.isObject()) return null;
        strict(n, ptr, K_ORDER);
        SortDirection dir = enumOf(n, "direction", ptr, SortDirection::fromWire,
                                   wires(SortDirection.values()));
        NullOrder nulls = enumOf(n, "nulls", ptr, NullOrder::fromWire, wires(NullOrder.values()));
        return new OrderBy(str(n, "ref", ""), dir == null ? SortDirection.ASC : dir, nulls);
    }

    // -------------------------------------------------------------- predicate

    private Predicate readPredicate(JsonNode n, String ptr) {
        if (n == null || !n.isObject()) {
            v.add(ErrorCode.PREDICATE_TYPE_MISSING, Ptr.key(ptr, "type"), "Predicate must be an object with a \"type\".");
            return null;
        }
        JsonNode t = n.get("type");
        if (t == null || !t.isTextual() || t.asText().isBlank()) {
            v.add(ErrorCode.PREDICATE_TYPE_MISSING, Ptr.key(ptr, "type"), "Predicate is missing required \"type\".");
            return null;
        }
        String type = t.asText();

        switch (type) {
            case "and", "or" -> {
                strict(n, ptr, K_LOGIC);
                List<Predicate> ops = new ArrayList<>();
                JsonNode arr = n.get("operands");
                if (arr != null && arr.isArray()) {
                    for (int i = 0; i < arr.size(); i++) {
                        Predicate c = readPredicate(arr.get(i), Ptr.idx(Ptr.key(ptr, "operands"), i));
                        if (c != null) ops.add(c);
                    }
                }
                // operands 为空是 **有定义** 的：and 恒真，or 恒假。
                return type.equals("and") ? new Predicate.And(ops) : new Predicate.Or(ops);
            }
            case "not" -> {
                strict(n, ptr, K_NOT);
                JsonNode o = n.get("operand");
                if (o == null || o.isNull()) {
                    v.add(ErrorCode.NOT_MISSING_OPERAND, Ptr.key(ptr, "operand"), "\"not\" requires an operand.");
                    return null;
                }
                Predicate inner = readPredicate(o, Ptr.key(ptr, "operand"));
                return inner == null ? null : new Predicate.Not(inner);
            }
            case "eq", "ne", "gt", "gte", "lt", "lte" -> {
                strict(n, ptr, K_COMPARE);
                Literal lit = readLiteral(n.get("value"), Ptr.key(ptr, "value"));
                if (lit == null) return null;
                return new Predicate.Comparison(str(n, "field", ""), CompareOp.fromWire(type), lit);
            }
            case "in", "notIn" -> {
                strict(n, ptr, K_INLIST);
                List<Literal> vals = new ArrayList<>();
                JsonNode arr = n.get("values");
                if (arr != null && arr.isArray()) {
                    for (int i = 0; i < arr.size(); i++) {
                        Literal l = readLiteral(arr.get(i), Ptr.idx(Ptr.key(ptr, "values"), i));
                        if (l != null) vals.add(l);
                    }
                }
                return new Predicate.InList(str(n, "field", ""), type.equals("notIn"), vals);
            }
            case "between" -> {
                strict(n, ptr, K_BETWEEN);
                // 关键区分：键缺失 => 错误（可能是忘了传）；键存在而值为 null => 显式无界。
                boolean hasLower = n.has("lower");
                boolean hasUpper = n.has("upper");
                if (!hasLower) v.add(ErrorCode.BETWEEN_BOUND_MISSING, Ptr.key(ptr, "lower"),
                        "\"between\" requires a \"lower\" key; use null to declare it unbounded.");
                if (!hasUpper) v.add(ErrorCode.BETWEEN_BOUND_MISSING, Ptr.key(ptr, "upper"),
                        "\"between\" requires an \"upper\" key; use null to declare it unbounded.");
                if (!hasLower || !hasUpper) return null;
                Bound lo = readBound(n.get("lower"), Ptr.key(ptr, "lower"));
                Bound up = readBound(n.get("upper"), Ptr.key(ptr, "upper"));
                if (lo == null || up == null) return null;
                return new Predicate.Between(str(n, "field", ""), lo, up,
                        bool(n, "lowerInclusive", true), bool(n, "upperInclusive", false));
            }
            case "isNull", "isNotNull" -> {
                strict(n, ptr, K_NULLCK);
                return new Predicate.NullCheck(str(n, "field", ""), type.equals("isNotNull"));
            }
            case "like", "startsWith", "endsWith" -> {
                strict(n, ptr, K_TEXT);
                return new Predicate.TextMatch(str(n, "field", ""), TextOp.fromWire(type),
                        str(n, "pattern", ""), str(n, "escape", null), bool(n, "ignoreCase", false));
            }
            default -> {
                if (type.startsWith("x:")) {
                    strict(n, ptr, K_EXT);
                    List<Literal> args = new ArrayList<>();
                    JsonNode arr = n.get("args");
                    if (arr != null && arr.isArray()) {
                        for (int i = 0; i < arr.size(); i++) {
                            Literal l = readLiteral(arr.get(i), Ptr.idx(Ptr.key(ptr, "args"), i));
                            if (l != null) args.add(l);
                        }
                    }
                    return new Predicate.Extension(str(n, "field", ""), type, args);
                }
                v.add(ErrorCode.PREDICATE_TYPE_UNKNOWN, Ptr.key(ptr, "type"),
                      "Unknown predicate type \"" + type + "\". Extension operators must use the \"x:\" namespace.");
                return null;
            }
        }
    }

    private Bound readBound(JsonNode n, String ptr) {
        if (n == null || n.isNull()) return new Bound.Unbounded();
        Literal lit = readLiteral(n, ptr);
        return lit == null ? null : new Bound.Value(lit);
    }

    // ---------------------------------------------------------------- literal

    private Literal readLiteral(JsonNode n, String ptr) {
        if (n == null || !n.isObject()) {
            v.add(ErrorCode.LITERAL_MALFORMED, ptr, "Literal must be an object of the form {\"t\":..,\"v\":..}.");
            return null;
        }
        strict(n, ptr, K_LIT);
        ValueType vt = ValueType.fromWire(str(n, "t", null));
        if (vt == null) {
            v.add(ErrorCode.LITERAL_MALFORMED, Ptr.key(ptr, "t"), "Literal is missing a known type tag \"t\".");
            return null;
        }
        if (vt == ValueType.NULL) return new Literal.Null();

        JsonNode val = n.get("v");
        if (val == null || val.isNull()) {
            v.add(ErrorCode.LITERAL_MALFORMED, Ptr.key(ptr, "v"),
                  "Literal of type \"" + vt.wire() + "\" requires a value; use {\"t\":\"null\"} for null.");
            return null;
        }
        return switch (vt) {
            case STRING    -> new Literal.Str(val.asText());
            case INT       -> new Literal.Int64(val.asLong());
            case DECIMAL   -> new Literal.Decimal(val.asText());
            case BOOL      -> new Literal.Bool(val.asBoolean());
            case DATE      -> new Literal.Date(val.asText());
            case TIMESTAMP -> new Literal.Timestamp(val.asText());
            case RELATIVE  -> readRelative(n, val.asText(), ptr);
            case NULL      -> new Literal.Null();
        };
    }

    /**
     * 相对时间字面量。三项都校验：duration 格式、锚点、时区。
     *
     * <p>时区库由平台提供（Java 用 JDK 内置 tzdb）。冷门时区在不同运行时之间
     * 可能有出入 —— 这是已知的跨实现一致性边界，见 docs/semantics.md。
     */
    private Literal readRelative(JsonNode n, String expr, String ptr) {
        boolean ok = true;
        if (!DURATION.matcher(expr).matches()) {
            v.add(ErrorCode.DURATION_MALFORMED, Ptr.key(ptr, "v"),
                  "Relative time must be an ISO-8601 duration (e.g. \"-P7D\"), got \"" + expr + "\".");
            ok = false;
        }
        String anchor = str(n, "anchor", null);
        if (anchor != null && !ANCHORS.contains(anchor)) {
            v.add(ErrorCode.ANCHOR_UNKNOWN, Ptr.key(ptr, "anchor"),
                  "Unknown anchor \"" + anchor + "\". Allowed: " + new TreeSet<>(ANCHORS) + ".");
            ok = false;
        }
        String tz = str(n, "tz", null);
        if (tz != null && !ZoneId.getAvailableZoneIds().contains(tz)) {
            v.add(ErrorCode.TIMEZONE_UNKNOWN, Ptr.key(ptr, "tz"),
                  "Unknown IANA timezone \"" + tz + "\".");
            ok = false;
        }
        return ok ? new Literal.Relative(expr, anchor, tz) : null;
    }

    // ----------------------------------------------------------------- helper

    /** 严格模式：未知键一律报错，绝不静默忽略。 */
    private void strict(JsonNode n, String ptr, Set<String> allowed) {
        Iterator<String> it = n.fieldNames();
        while (it.hasNext()) {
            String f = it.next();
            if (!allowed.contains(f)) {
                v.add(ErrorCode.UNKNOWN_FIELD, Ptr.key(ptr, f),
                      "Unknown field \"" + f + "\". Allowed here: " + new TreeSet<>(allowed) + ".");
            }
        }
    }

    /**
     * 读取枚举字段。
     *
     * <p>键缺失 → 返回 null（走默认值）；键存在但取值未定义 → 报
     * {@code ENUM_VALUE_UNKNOWN}。
     *
     * <p>这一层不能省：静默丢弃未知枚举值，意味着查询会悄悄换一种语义执行 ——
     * {@code granularity: "fortnight"} 被丢掉后按原始粒度分组，结果行数完全不同，
     * 但看上去毫无异常。
     */
    private <E> E enumOf(JsonNode n, String field, String ptr,
                         Function<String, E> parser, String allowed) {
        String raw = str(n, field, null);
        if (raw == null) return null;
        E parsed = parser.apply(raw);
        if (parsed == null) {
            v.add(ErrorCode.ENUM_VALUE_UNKNOWN, Ptr.key(ptr, field),
                  "Unknown value \"" + raw + "\" for \"" + field + "\". Allowed: " + allowed + ".");
        }
        return parsed;
    }

    private static String wires(Object[] values) {
        List<String> out = new ArrayList<>();
        for (Object o : values) {
            try { out.add((String) o.getClass().getMethod("wire").invoke(o)); }
            catch (Exception e) { out.add(o.toString()); }
        }
        Collections.sort(out);
        return out.toString();
    }

    private static String str(JsonNode n, String f, String dflt) {
        JsonNode x = n.get(f);
        return (x == null || x.isNull() || !x.isValueNode()) ? dflt : x.asText();
    }

    private static long lng(JsonNode n, String f, long dflt) {
        JsonNode x = n.get(f);
        return (x == null || !x.isNumber()) ? dflt : x.asLong();
    }

    private static boolean bool(JsonNode n, String f, boolean dflt) {
        JsonNode x = n.get(f);
        return (x == null || !x.isBoolean()) ? dflt : x.asBoolean();
    }
}
