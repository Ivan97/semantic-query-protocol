package dev.sqp.compact;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.FieldKind;
import dev.sqp.model.ValueType;
import dev.sqp.validate.*;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 紧凑绑定（query string）解析器。
 *
 * <p>协议有两种绑定，一个语义模型：<b>规范形式</b>（Canonical JSON，完整、
 * 无歧义、可校验）与<b>紧凑形式</b>（query string，表达力是规范形式的
 * <b>真子集</b>，用于仪表盘链接、调试、curl）。
 *
 * <p>存在的理由很实际：一个正确但难写的协议会被调用方绕过 —— 他们会自己包一层
 * 「更好用」的封装，而那层封装往往把辛苦建立的保证又拆掉了。
 *
 * <p>四条规则：
 * <ol>
 *   <li>紧凑 → 规范是<b>确定性全函数</b>：单向、无损、同一输入必然产出同一结果</li>
 *   <li>紧凑<b>严格更弱</b>。表达不了就报错，<b>绝不猜测</b></li>
 *   <li>严格模式：未知修饰符一律报错</li>
 *   <li>{@code ?echo=canonical} 返回脱糖后的规范查询，可平滑升级</li>
 * </ol>
 *
 * <p>词法约定<b>不可配置</b> —— 可配置的分隔符会让同一条链接在不同部署下
 * 含义不同，可分享性随之消失。
 *
 * <p>值的类型一律由模型 schema 决定，<b>绝不从字面量猜</b>：
 * {@code ?seller_nick=0001} 在 schema 声明为 string 时就是字符串 {@code "0001"}。
 */
public final class CompactParser {

    /** 保留参数名。其余参数一律视为字段过滤条件。 */
    public static final Set<String> RESERVED = Set.of(
            "select", "orderBy", "limit", "cursor",
            "tenant", "actor", "purpose",
            "waitMs", "timeoutMs", "maxBytesScanned", "echo");

    /** 字段可用的修饰符。 */
    public static final Set<String> MODIFIERS = Set.of("op", "ic", "escape");

    /** 无需值的运算符。 */
    public static final Set<String> VALUELESS_OPS = Set.of("isNull", "isNotNull");

    private static final Set<String> GRANULARITIES =
            Set.of("hour", "day", "week", "month", "quarter", "year");
    /**
     * 时间抽取与截断共用 {@code :} 这一个槽位。
     *
     * <p>两个名字集合不重叠，所以共用槽位不会有歧义，而且<b>互斥是语法保证的</b> ——
     * 紧凑形式里根本写不出「既截断又抽取」。规范形式是两个独立的键，
     * 那边的互斥得靠校验器（{@code DATE_PART_WITH_GRANULARITY}）。
     */
    private static final Set<String> DATE_PARTS =
            Set.of("hourOfDay", "dayOfWeek", "dayOfMonth", "dayOfYear",
                   "monthOfYear", "quarterOfYear");
    private static final Set<String> AGGS =
            Set.of("sum", "avg", "min", "max", "count", "countDistinct");
    private static final Set<String> DIRECTIONS = Set.of("asc", "desc");
    private static final Set<String> NULLS = Set.of("first", "last");

    private static final Set<String> COMPARE_OPS = Set.of("eq", "ne", "gt", "gte", "lt", "lte");
    private static final Set<String> TEXT_OPS = Set.of("like", "startsWith", "endsWith");
    private static final Set<String> LIST_OPS = Set.of("in", "notIn");
    private static final Set<String> ALL_OPS = new TreeSet<>() {{
        addAll(COMPARE_OPS); addAll(TEXT_OPS); addAll(LIST_OPS);
        addAll(VALUELESS_OPS); add("between");
    }};

    private static final Pattern INT_RE = Pattern.compile("^[+-]?\\d+$");
    private static final Pattern DECIMAL_RE = Pattern.compile("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)$");

    /** 非字段类 JSON Pointer 到紧凑参数名的固定映射。 */
    private static final Map<String, String> STATIC_TARGETS = Map.ofEntries(
            Map.entry("/model", "model"),
            Map.entry("/select", "select"),
            Map.entry("/orderBy", "orderBy"),
            Map.entry("/page/limit", "limit"),
            Map.entry("/page/cursor", "cursor"),
            Map.entry("/context", "actor"),
            Map.entry("/context/tenant", "tenant"),
            Map.entry("/context/actor", "actor"),
            Map.entry("/context/purpose", "purpose"),
            Map.entry("/options/waitMs", "waitMs"),
            Map.entry("/options/timeoutMs", "timeoutMs"),
            Map.entry("/options/maxBytesScanned", "maxBytesScanned"));

    private static final ObjectMapper M = new ObjectMapper();

    private final ModelRegistry registry;
    private final QueryValidator validator;

    public CompactParser(ModelRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
        this.validator = new QueryValidator(registry);
    }

    // ------------------------------------------------------------ entrypoint

    public CompactResult parse(String modelName, String queryString) {
        ModelSpec model = registry.get(modelName).orElse(null);
        Violations v = new Violations();

        Map<String, String> reserved = new LinkedHashMap<>();
        Map<String, Map<String, String>> fields = new LinkedHashMap<>();
        List<String> order = new ArrayList<>();
        bucket(queryString, reserved, fields, order, v);
        if (!v.isEmpty()) return new CompactResult(false, null, v.list());

        ObjectNode canonical = M.createObjectNode();
        canonical.put("model", modelName);

        ArrayNode select = select(reserved.get("select"), model, v);
        if (select != null) canonical.set("select", select);

        Map<String, String> provenance = new LinkedHashMap<>();
        JsonNode where = where(fields, order, model, provenance, v);
        if (where != null) canonical.set("where", where);

        ArrayNode orderBy = orderBy(reserved.get("orderBy"), v);
        if (orderBy != null && !orderBy.isEmpty()) canonical.set("orderBy", orderBy);

        ObjectNode page = page(reserved, v);
        if (!page.isEmpty()) canonical.set("page", page);

        ObjectNode ctx = M.createObjectNode();
        for (String k : List.of("tenant", "actor", "purpose")) {
            if (reserved.containsKey(k)) ctx.put(k, reserved.get(k));
        }
        canonical.set("context", ctx);

        ObjectNode options = options(reserved, v);
        if (!options.isEmpty()) canonical.set("options", options);

        if (!v.isEmpty()) return new CompactResult(false, canonical, v.list());

        // 脱糖成功，交给规范形式那一套校验器 —— 两种绑定共用同一套规则。
        ValidationResult r = validator.validate(canonical);
        if (r.valid()) return new CompactResult(true, canonical, List.of());

        // 把 JSON Pointer 翻译回紧凑参数名，让报错指向用户实际写的东西。
        List<Violation> translated = new ArrayList<>();
        for (Violation x : r.violations()) {
            translated.add(new Violation(x.code(), x.category(), x.message(),
                    translate(x.target(), provenance), x.retryable()));
        }
        return new CompactResult(false, canonical, translated);
    }

    // ----------------------------------------------------------------- 分桶

    private void bucket(String qs, Map<String, String> reserved,
                        Map<String, Map<String, String>> fields,
                        List<String> order, Violations v) {
        if (qs == null || qs.isBlank()) return;
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String key = decode(eq < 0 ? pair : pair.substring(0, eq));
            String value = eq < 0 ? "" : decode(pair.substring(eq + 1));

            if (RESERVED.contains(key)) { reserved.put(key, value); continue; }

            int dot = key.indexOf('.');
            String field = dot < 0 ? key : key.substring(0, dot);
            String modifier = dot < 0 ? null : key.substring(dot + 1);

            if (modifier != null && !MODIFIERS.contains(modifier)) {
                v.add(ErrorCode.COMPACT_UNKNOWN_MODIFIER, key,
                        "Unknown modifier \"." + modifier + "\". Allowed: "
                        + new TreeSet<>(MODIFIERS) + ".");
                continue;
            }
            if (field.isEmpty()) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, key, "Empty parameter name.");
                continue;
            }
            Map<String, String> slot = fields.computeIfAbsent(field, k -> new LinkedHashMap<>());
            if (!order.contains(field)) order.add(field);
            slot.put(modifier == null ? "value" : modifier, value);
        }
    }

    // ---------------------------------------------------------------- select

    private ArrayNode select(String raw, ModelSpec model, Violations v) {
        if (raw == null || raw.isBlank()) {
            v.add(ErrorCode.SELECT_EMPTY, "select", "select is required in the compact binding.");
            return null;
        }
        ArrayNode out = M.createArrayNode();
        for (String item : splitEscaped(raw, ",")) {
            item = item.trim();
            if (item.isEmpty()) continue;
            if (item.indexOf('=') >= 0) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "select",
                        "Custom aliases are not expressible in the compact binding (\"" + item
                        + "\"). Use the canonical form.");
                return null;
            }

            String name = item, gran = null, agg = null;
            int at = item.indexOf('@');
            int colon = item.indexOf(':');
            if (at >= 0) { name = item.substring(0, at); agg = item.substring(at + 1); }
            else if (colon >= 0) { name = item.substring(0, colon); gran = item.substring(colon + 1); }

            FieldSpec spec = model == null ? null : model.field(name).orElse(null);
            boolean isMeasure = spec != null && spec.kind() == FieldKind.MEASURE;

            boolean isGranularity = gran != null && GRANULARITIES.contains(gran);
            boolean isDatePart = gran != null && DATE_PARTS.contains(gran);
            if (gran != null) {
                if (!isGranularity && !isDatePart) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "select",
                            "Unknown time bucket \"" + gran + "\". Truncation: "
                            + new TreeSet<>(GRANULARITIES) + "; extraction: "
                            + new TreeSet<>(DATE_PARTS) + ".");
                    return null;
                }
                if (isMeasure) {
                    v.add(ErrorCode.COMPACT_UNSUPPORTED, "select",
                            "Time bucketing applies to dimensions only; \"" + name
                            + "\" is a measure.");
                    return null;
                }
            }
            if (agg != null) {
                if (!AGGS.contains(agg)) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "select",
                            "Unknown aggregation \"" + agg + "\". Allowed: " + new TreeSet<>(AGGS) + ".");
                    return null;
                }
                if (spec != null && !isMeasure) {
                    v.add(ErrorCode.COMPACT_UNSUPPORTED, "select",
                            "Aggregation applies to measures only; \"" + name + "\" is a dimension.");
                    return null;
                }
            }

            ObjectNode proj = M.createObjectNode();
            if (isMeasure) {
                proj.put("kind", "measure").put("measure", name);
                if (agg != null) proj.put("agg", agg);
                proj.put("as", agg != null ? name + "_" + agg : name);
            } else {
                proj.put("kind", "dimension").put("field", name);
                if (isGranularity) proj.put("granularity", gran);
                else if (isDatePart) proj.put("datePart", gran);
                proj.put("as", name);
            }
            out.add(proj);
        }
        if (out.isEmpty()) {
            v.add(ErrorCode.SELECT_EMPTY, "select", "select is empty.");
            return null;
        }
        return out;
    }

    // ----------------------------------------------------------------- where

    /**
     * 所有字段条件按 query string 中首次出现的顺序合取。
     *
     * <p>紧凑形式只产生「叶子的扁平 AND」—— OR、NOT、嵌套都需要规范形式。
     */
    private JsonNode where(Map<String, Map<String, String>> fields, List<String> order,
                           ModelSpec model, Map<String, String> provenance, Violations v) {
        List<String> names = new ArrayList<>();
        List<JsonNode> nodes = new ArrayList<>();
        for (String field : order) {
            JsonNode leaf = leaf(field, fields.get(field), model, v);
            if (leaf != null) { names.add(field); nodes.add(leaf); }
        }
        if (nodes.isEmpty()) return null;
        if (nodes.size() == 1) {
            provenance.put("/where", names.get(0));
            return nodes.get(0);
        }
        ObjectNode and = M.createObjectNode();
        and.put("type", "and");
        ArrayNode ops = and.putArray("operands");
        for (int i = 0; i < nodes.size(); i++) {
            provenance.put("/where/operands/" + i, names.get(i));
            ops.add(nodes.get(i));
        }
        return and;
    }

    private JsonNode leaf(String field, Map<String, String> parts, ModelSpec model, Violations v) {
        FieldSpec spec = model == null ? null : model.field(field).orElse(null);
        String raw = parts.get("value");
        String op = parts.get("op");

        if (op != null) {
            if (op.startsWith("x:")) {
                v.add(ErrorCode.COMPACT_UNSUPPORTED, field + ".op",
                        "Extension operator \"" + op + "\" is only expressible in the canonical form.");
                return null;
            }
            if (!ALL_OPS.contains(op)) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field + ".op",
                        "Unknown operator \"" + op + "\". Allowed: " + ALL_OPS + ".");
                return null;
            }
        }

        if (op != null && VALUELESS_OPS.contains(op)) {
            if (raw != null) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                        "Operator \"" + op + "\" takes no value, but \"" + field + "\" was given one.");
                return null;
            }
            ObjectNode n = M.createObjectNode();
            return n.put("type", op).put("field", field);
        }

        if (raw == null) {
            v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                    "\"" + field + "\" has a modifier but no value.");
            return null;
        }

        String[] range = splitRange(raw);
        if (range != null || "between".equals(op)) {
            if (range != null && range[0].isEmpty() && range[1].isEmpty()) {
                v.add(ErrorCode.BETWEEN_BOTH_UNBOUNDED, field,
                        "Both bounds are unbounded; that is not a condition — omit the parameter.");
                return null;
            }
            ObjectNode n = M.createObjectNode();
            n.put("type", "between").put("field", field);
            String lo = range == null ? raw : range[0];
            String hi = range == null ? "" : range[1];
            if (lo.isEmpty()) n.putNull("lower"); else n.set("lower", literal(lo, spec, field, v));
            if (hi.isEmpty()) n.putNull("upper"); else n.set("upper", literal(hi, spec, field, v));
            n.put("lowerInclusive", true).put("upperInclusive", false);
            return n;
        }

        List<String> values = splitEscaped(raw, ",");

        if (op != null && TEXT_OPS.contains(op)) {
            ObjectNode n = M.createObjectNode();
            n.put("type", op).put("field", field).put("pattern", values.get(0));
            if (parts.containsKey("escape")) n.put("escape", parts.get("escape"));
            n.put("ignoreCase", "true".equals(parts.get("ic")));
            return n;
        }

        if ((op != null && LIST_OPS.contains(op)) || (op == null && values.size() > 1)) {
            ObjectNode n = M.createObjectNode();
            n.put("type", op == null ? "in" : op).put("field", field);
            ArrayNode arr = n.putArray("values");
            for (String x : values) arr.add(literal(x, spec, field, v));
            return n;
        }

        ObjectNode n = M.createObjectNode();
        n.put("type", op == null ? "eq" : op).put("field", field);
        n.set("value", literal(values.get(0), spec, field, v));
        return n;
    }

    /** 类型由 schema 决定，绝不从字面量猜。 */
    private ObjectNode literal(String raw, FieldSpec spec, String field, Violations v) {
        ObjectNode n = M.createObjectNode();
        if (spec == null) {
            // 字段不在模型里 —— 交给校验器报 FIELD_NOT_FOUND，这里给个占位。
            return n.put("t", "string").put("v", raw);
        }
        ValueType t = spec.type();
        switch (t) {
            case INT -> {
                if (!INT_RE.matcher(raw).matches()) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                            "Field \"" + field + "\" is int, but \"" + raw + "\" is not an integer.");
                    return n.put("t", "int").put("v", 0L);
                }
                return n.put("t", "int").put("v", Long.parseLong(raw));
            }
            case DECIMAL -> {
                if (!DECIMAL_RE.matcher(raw).matches()) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                            "Field \"" + field + "\" is decimal, but \"" + raw + "\" is not a number.");
                    return n.put("t", "decimal").put("v", "0");
                }
                return n.put("t", "decimal").put("v", raw);
            }
            case BOOL -> {
                if (!"true".equals(raw) && !"false".equals(raw)) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                            "Field \"" + field + "\" is bool, but \"" + raw
                            + "\" is neither true nor false.");
                    return n.put("t", "bool").put("v", false);
                }
                return n.put("t", "bool").put("v", "true".equals(raw));
            }
            default -> { return n.put("t", t.wire()).put("v", raw); }
        }
    }

    // ------------------------------------------------------- orderBy / page

    private ArrayNode orderBy(String raw, Violations v) {
        ArrayNode out = M.createArrayNode();
        if (raw == null || raw.isBlank()) return out;
        for (String item : splitEscaped(raw, ",")) {
            String[] parts = item.split(":");
            ObjectNode e = M.createObjectNode();
            e.put("ref", parts[0]);
            if (parts.length > 1) {
                if (!DIRECTIONS.contains(parts[1])) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "orderBy",
                            "Unknown sort direction \"" + parts[1] + "\". Allowed: "
                            + new TreeSet<>(DIRECTIONS) + ".");
                    return M.createArrayNode();
                }
                e.put("direction", parts[1]);
            }
            if (parts.length > 2) {
                if (!NULLS.contains(parts[2])) {
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "orderBy",
                            "Unknown nulls position \"" + parts[2] + "\". Allowed: "
                            + new TreeSet<>(NULLS) + ".");
                    return M.createArrayNode();
                }
                e.put("nulls", parts[2]);
            }
            if (parts.length > 3) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "orderBy",
                        "Too many qualifiers in \"" + item + "\"; expected ref[:direction[:nulls]].");
                return M.createArrayNode();
            }
            out.add(e);
        }
        return out;
    }

    private ObjectNode page(Map<String, String> reserved, Violations v) {
        ObjectNode page = M.createObjectNode();
        if (reserved.containsKey("limit")) {
            Long n = longOrNull(reserved.get("limit"));
            if (n == null) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "limit",
                        "limit must be an integer, got \"" + reserved.get("limit") + "\".");
            } else page.put("limit", n);
        }
        String cursor = reserved.get("cursor");
        if (cursor != null && !cursor.isEmpty()) page.put("cursor", cursor);
        return page;
    }

    private ObjectNode options(Map<String, String> reserved, Violations v) {
        ObjectNode o = M.createObjectNode();
        for (String key : List.of("waitMs", "timeoutMs", "maxBytesScanned")) {
            if (!reserved.containsKey(key)) continue;
            Long n = longOrNull(reserved.get(key));
            if (n == null) {
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, key,
                        key + " must be an integer, got \"" + reserved.get(key) + "\".");
            } else o.put(key, n);
        }
        return o;
    }

    // ---------------------------------------------------------------- helper

    /**
     * 把规范形式的 JSON Pointer 翻译回用户实际写的紧凑参数名。
     *
     * <p>这是紧凑绑定能给出好报错的关键：用户写的是 {@code mobile.op=like}，
     * 报错就该指向 {@code mobile.op}，而不是脱糖后的 {@code /where/type}。
     */
    static String translate(String pointer, Map<String, String> provenance) {
        String direct = STATIC_TARGETS.get(pointer);
        if (direct != null) return direct;

        List<String> prefixes = new ArrayList<>(provenance.keySet());
        prefixes.sort(Comparator.comparingInt(String::length).reversed());
        for (String prefix : prefixes) {
            if (pointer.equals(prefix) || pointer.startsWith(prefix + "/")) {
                String suffix = pointer.substring(prefix.length());
                String param = provenance.get(prefix);
                if (suffix.equals("/type")) return param + ".op";
                if (suffix.equals("/escape")) return param + ".escape";
                return param;
            }
        }
        for (Map.Entry<String, String> e : STATIC_TARGETS.entrySet()) {
            if (pointer.startsWith(e.getKey() + "/")) return e.getValue();
        }
        if (pointer.startsWith("/select")) return "select";
        if (pointer.startsWith("/orderBy")) return "orderBy";
        return pointer;
    }

    /** 按分隔符切分，反斜杠转义的分隔符不参与切分。 */
    static List<String> splitEscaped(String s, String sep) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '\\' && i + 1 < s.length()) { cur.append(s.charAt(i + 1)); i += 2; continue; }
            if (s.startsWith(sep, i)) { out.add(cur.toString()); cur.setLength(0); i += sep.length(); continue; }
            cur.append(s.charAt(i)); i++;
        }
        out.add(cur.toString());
        return out;
    }

    /** 检测未转义的 {@code ..}。返回 {lower, upper}，非区间返回 null。 */
    static String[] splitRange(String s) {
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '\\') { i += 2; continue; }
            if (s.startsWith("..", i)) {
                return new String[]{ unescape(s.substring(0, i)), unescape(s.substring(i + 2)) };
            }
            i++;
        }
        return null;
    }

    static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '\\' && i + 1 < s.length()) { out.append(s.charAt(i + 1)); i += 2; continue; }
            out.append(s.charAt(i)); i++;
        }
        return out.toString();
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static Long longOrNull(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return null; }
    }
}
