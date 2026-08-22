package dev.sqp.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.meta.*;
import dev.sqp.model.*;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.Violation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 模型元数据读取器。
 *
 * <p>与 {@link QueryReader} 不同，这里是宽松的：模型定义是服务端配置，
 * 由运维掌控，不是不可信输入。严格模式的价值在于挡住调用方的笔误，
 * 对自家配置文件用同一套标准只会徒增摩擦。
 */
public final class ModelSpecReader {

    /**
     * lint 一份模型<b>文档</b> —— 读不成就报 {@code MODEL_UNPARSEABLE}，绝不抛。
     *
     * <p>这是 {@code LintModel} 这条控制面路径的入口，与
     * {@link ModelLinter#lint(dev.sqp.meta.ModelSpec)} 的区别在于<b>输入是什么</b>：
     *
     * <ul>
     *   <li>{@code ModelLinter.lint} 收已经解析好的 spec —— 它看不到
     *       「作者写错了函数名」这类问题，因为那种文档<b>根本解析不出来</b>。</li>
     *   <li>这里收原始文档，所以覆盖得到解析期的那十来条拒绝。</li>
     * </ul>
     *
     * <p><b>lint 必须看到作者写的那份文档</b>，而不是归一化之后的结果 ——
     * 这也是 {@code LintModelRequest} 传 JSON 而不是 proto {@code ModelSpec} 的理由：
     * 后者是 {@code GetModel} 的输出投影，那些畸形写法在里面根本表达不出来。
     */
    public static ModelLinter.Result lintDocument(JsonNode doc) {
        ModelSpec model;
        try {
            model = fromNode(doc);
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            return new ModelLinter.Result(
                    List.of(Violation.of(ErrorCode.MODEL_UNPARSEABLE, "/", msg)),
                    List.of());
        }
        return ModelLinter.lint(model);
    }

    private static final ObjectMapper M = new ObjectMapper();

    private ModelSpecReader() {}

    public static ModelSpec fromPath(Path p) throws IOException {
        return fromPath(p, Map.of());
    }

    /**
     * 加载引擎画像目录。
     *
     * <p>画像属于<b>引擎</b>而非模型 —— 一份画像被所有跑在该引擎上的模型共享。
     * 这正是「未声明的能力默认拒绝」划得来的原因：成本只是「每个引擎写一次」。
     */
    public static Map<String, EngineSpec> loadEngines(Path directory) throws IOException {
        Map<String, EngineSpec> out = new LinkedHashMap<>();
        try (var s = Files.list(directory)) {
            for (Path f : s.filter(x -> x.toString().endsWith(".json")).sorted().toList()) {
                try (InputStream in = Files.newInputStream(f)) {
                    EngineSpec e = engineFromNode(M.readTree(in));
                    if (e != null) out.put(e.family(), e);
                }
            }
        }
        return out;
    }

    public static ModelSpec fromPath(Path p, Map<String, EngineSpec> engines) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            return fromNode(M.readTree(in), engines);
        }
    }

    public static ModelSpec fromNode(JsonNode n) {
        return fromNode(n, Map.of());
    }

    /** 解析一份引擎画像。inline 与独立文件共用这段。 */
    static EngineSpec engineFromNode(JsonNode e) {
        if (e == null || !e.isObject()) return null;
        Map<Capability, CapabilitySupport> caps = new EnumMap<>(Capability.class);
        JsonNode cs = e.get("capabilities");
        if (cs != null) {
            Iterator<String> it = cs.fieldNames();
            while (it.hasNext()) {
                String k = it.next();
                Capability cap = Capability.fromWire(k);
                CapabilitySupport sup = CapabilitySupport.fromWire(cs.get(k).asText());
                if (cap != null && sup != null) caps.put(cap, sup);
            }
        }
        List<HintSpec> hs = new ArrayList<>();
        JsonNode hints = e.get("hints");
        if (hints != null) for (JsonNode h : hints) {
            List<String> vals = new ArrayList<>();
            JsonNode vs = h.get("values");
            if (vs != null) for (JsonNode x : vs) vals.add(x.asText());
            hs.add(new HintSpec(text(h, "name", ""), text(h, "type", "int"),
                    h.has("min") ? h.get("min").asLong() : null,
                    h.has("max") ? h.get("max").asLong() : null,
                    vals, text(h, "unit", null), text(h, "description", null)));
        }
        // 函数支持度。与能力同一条默认：未声明即不支持。
        // 未知函数名【不能静默丢弃】—— 那会让画像里一个拼错的名字表现为
        // 「这个引擎不支持该函数」，而报错会指向模型，指错地方。
        Map<Fn, CapabilitySupport> fns = new EnumMap<>(Fn.class);
        JsonNode fnNode = e.get("functions");
        if (fnNode != null) {
            Iterator<String> it = fnNode.fieldNames();
            while (it.hasNext()) {
                String k = it.next();
                Fn fn = Fn.fromWire(k);
                if (fn == null) {
                    throw new IllegalArgumentException(
                            "Engine profile \"" + text(e, "family", "") + "\" declares unknown "
                            + "function \"" + k + "\". Known: " + wireNames());
                }
                CapabilitySupport sup = CapabilitySupport.fromWire(fnNode.get(k).asText());
                if (sup != null) fns.put(fn, sup);
            }
        }
        return new EngineSpec(text(e, "family", ""), caps, fns, hs);
    }

    public static ModelSpec fromNode(JsonNode n, Map<String, EngineSpec> engines) {
        List<FieldSpec> fields = new ArrayList<>();
        JsonNode fs = n.get("fields");
        if (fs != null) for (JsonNode f : fs) fields.add(field(f));

        List<OperatorSpec> ops = new ArrayList<>();
        JsonNode os = n.get("operators");
        if (os != null) for (JsonNode o : os) {
            List<ValueType> vts = new ArrayList<>();
            JsonNode vt = o.get("valueTypes");
            if (vt != null) for (JsonNode x : vt) vts.add(ValueType.fromWire(x.asText()));
            ops.add(new OperatorSpec(text(o, "name", ""), o.path("arity").asInt(0), vts, text(o, "description", null)));
        }

        Limits limits = Limits.NONE;
        JsonNode l = n.get("limits");
        if (l != null) {
            limits = new Limits(l.path("maxSize").asLong(0), l.path("maxOffset").asLong(0),
                                l.path("timeoutMs").asLong(0), l.path("maxBytesScanned").asLong(0));
        }
        EngineSpec engine = null;
        JsonNode e = n.get("engine");
        if (e != null && e.isTextual()) {
            // 按名引用共享画像。引用不存在的画像必须 **启动即失败** ——
            // 静默置空会让能力检查悄悄关掉，那正是这套设计要消灭的失败模式。
            engine = engines.get(e.asText());
            if (engine == null) {
                throw new IllegalArgumentException(
                        "Model \"" + text(n, "name", "") + "\" references engine profile \""
                        + e.asText() + "\", but it was not found in " + new TreeSet<>(engines.keySet()) + ".");
            }
        } else if (e != null && e.isObject()) {
            engine = engineFromNode(e);
        }

        PhysicalBinding physical = null;
        JsonNode ph = n.get("physical");
        if (ph != null && ph.isObject()) {
            List<PartitionKey> pks = new ArrayList<>();
            JsonNode arr = ph.get("partitionKeys");
            if (arr != null) for (JsonNode k : arr) {
                pks.add(new PartitionKey(text(k, "field", ""), text(k, "column", ""),
                        text(k, "format", null), k.path("required").asBoolean(false)));
            }
            List<Relation> rels = new ArrayList<>();
            JsonNode rs = ph.get("relations");
            if (rs != null) for (JsonNode r : rs) {
                List<String> rg = new ArrayList<>();
                JsonNode rgn = r.get("grain");
                if (rgn != null) for (JsonNode x : rgn) rg.add(x.asText());

                List<JoinColumn> on = new ArrayList<>();
                JsonNode onn = r.get("on");
                if (onn != null) for (JsonNode c : onn) {
                    on.add(new JoinColumn(text(c, "local", ""), text(c, "foreign", "")));
                }
                // kind 没有默认值 —— 读不出来就是 null，lint 会拒。
                // 给它默认 left 等于替模型作者做了一个「会不会丢行」的决定
                rels.add(new Relation(text(r, "name", ""), text(r, "table", ""),
                        text(r, "alias", null), rg, on,
                        JoinKind.fromWire(text(r, "kind", null))));
            }
            List<Rollup> rollups = new ArrayList<>();
            JsonNode rus = ph.get("rollups");
            if (rus != null) for (JsonNode r : rus) {
                List<String> rg = new ArrayList<>();
                JsonNode rgn = r.get("grain");
                if (rgn != null) for (JsonNode x : rgn) rg.add(x.asText());

                List<RollupMeasure> ms = new ArrayList<>();
                JsonNode msn = r.get("measures");
                if (msn != null) for (JsonNode m : msn) {
                    // agg 读不出来就是 null，lint 会拒 —— 与 Relation.kind 同一条。
                    // 猜一个（比如默认 sum）等于替模型作者决定「这一列到底是什么」，
                    // 而选错了是静默算错。
                    ms.add(new RollupMeasure(text(m, "field", ""),
                            Agg.fromWire(text(m, "agg", null)), text(m, "column", "")));
                }
                rollups.add(new Rollup(text(r, "table", ""), rg, ms));
            }
            physical = new PhysicalBinding(text(ph, "table", null), pks,
                    text(ph, "alias", null), rels, rollups);
        }

        List<String> grain = new ArrayList<>();
        JsonNode g = n.get("grain");
        if (g != null && g.isArray()) for (JsonNode x : g) grain.add(x.asText());

        return new ModelSpec(text(n, "name", ""), text(n, "displayName", null),
                             fields, ops, limits, null, engine,
                             WeekStart.fromWire(text(n, "weekStart", "monday")), physical,
                             grain,
                             ComparePolicy.fromWire(text(n, "comparePolicy", "strict")));
    }

    private static FieldSpec field(JsonNode f) {
        Set<String> allowedOps = new LinkedHashSet<>();
        JsonNode ao = f.get("allowedOps");
        if (ao != null) for (JsonNode x : ao) allowedOps.add(x.asText());

        Set<Agg> allowedAggs = new LinkedHashSet<>();
        JsonNode aa = f.get("allowedAggs");
        if (aa != null) for (JsonNode x : aa) {
            Agg a = Agg.fromWire(x.asText());
            if (a != null) allowedAggs.add(a);
        }

        return new FieldSpec(
                text(f, "name", ""),
                FieldKind.fromWire(text(f, "kind", "dimension")),
                ValueType.fromWire(text(f, "type", "string")),
                text(f, "displayName", null),
                text(f, "unit", null),
                f.path("selectable").asBoolean(false),
                f.path("filterable").asBoolean(false),
                f.path("groupable").asBoolean(false),
                f.path("temporal").asBoolean(false),
                allowedOps,
                allowedAggs,
                Agg.fromWire(text(f, "defaultAgg", null)),
                expr(f.get("expr"), text(f, "name", "")),
                text(f, "from", null));
    }

    /**
     * 计算字段表达式。
     *
     * <p>这一段是读取器里<b>唯一严格的地方</b>，与文件头「模型是自家配置，宽松即可」
     * 那条并不矛盾：宽松的代价在别处只是「配了没生效」，在这里却是
     * <b>静默换一列</b> —— 函数名拼错、形状写歪，如果按宽松处理返回 null，
     * 这个字段就退化成裸列名，查出来是另一列的值，而且一路绿着。
     * 本仓库为 {@code fromWire} 返回 null 这种形状出过 7 个洞，见交接文档 §7。
     */
    private static FieldExpr expr(JsonNode n, String fieldName) {
        if (n == null || n.isNull()) return null;
        String where = "Field \"" + fieldName + "\" expr";
        if (!n.isObject()) throw new IllegalArgumentException(where + " must be an object.");

        int forms = (n.has("fn") ? 1 : 0) + (n.has("bindings") ? 1 : 0)
                  + (n.has("column") ? 1 : 0);
        if (forms != 1) {
            throw new IllegalArgumentException(where + " must declare exactly one of "
                    + "\"column\" (a physical column), \"fn\" (portable function) or "
                    + "\"bindings\" (engine-bound SQL); got " + forms + ".");
        }
        if (n.has("column")) {
            String col = text(n, "column", "");
            if (col.isBlank()) {
                throw new IllegalArgumentException(where + " column must not be blank.");
            }
            return new FieldExpr.Column(col);
        }
        boolean hasBindings = n.has("bindings");
        if (hasBindings) {
            JsonNode b = n.get("bindings");
            if (!b.isObject() || b.isEmpty()) {
                throw new IllegalArgumentException(where + " bindings must be a non-empty object "
                        + "keyed by engine family.");
            }
            Map<String, String> out = new LinkedHashMap<>();
            Iterator<String> it = b.fieldNames();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, b.get(k).asText());
            }
            return new FieldExpr.Native(out);
        }
        return call(n, where);
    }

    private static FieldExpr.Call call(JsonNode n, String where) {
        String name = text(n, "fn", "");
        Fn fn = Fn.fromWire(name);
        if (fn == null) {
            throw new IllegalArgumentException(where + " references unknown function \"" + name
                    + "\". The neutral set is closed: " + wireNames()
                    + ". Engine-specific functions go in \"bindings\".");
        }
        List<FieldExpr.Arg> args = new ArrayList<>();
        JsonNode as = n.get("args");
        if (as != null) for (JsonNode a : as) args.add(arg(a, where));
        return new FieldExpr.Call(fn, args);
    }

    private static FieldExpr.Arg arg(JsonNode a, String where) {
        if (a == null || !a.isObject()) {
            throw new IllegalArgumentException(where + " has a malformed argument.");
        }
        if (a.has("fn")) return call(a, where);
        if (a.has("field")) return new FieldExpr.FieldRef(a.get("field").asText());
        if (a.has("const")) return new FieldExpr.Const(constant(a.get("const"), where));
        throw new IllegalArgumentException(where
                + " argument must be one of {\"field\"}, {\"const\"} or a nested {\"fn\"}.");
    }

    /**
     * 模型常量。沿用协议的带类型字面量，但<b>类型集合更窄</b>。
     *
     * <p>只放行 string / int / decimal / bool。日期与相对时间被挡在外面是有意的：
     * 相对时间要在<b>查询期</b>按调用方时区求值，写进模型就意味着
     * 「这个字段的含义随查询时刻漂移」，而模型是被治理、被版本化的东西。
     */
    private static Literal constant(JsonNode c, String where) {
        if (c == null || !c.isObject() || !c.has("t") || !c.has("v")) {
            throw new IllegalArgumentException(where
                    + " constant must be a typed literal {\"t\":..,\"v\":..}.");
        }
        ValueType t = ValueType.fromWire(c.get("t").asText());
        JsonNode v = c.get("v");
        if (t == null) {
            throw new IllegalArgumentException(where + " constant has unknown type \""
                    + c.get("t").asText() + "\".");
        }
        return switch (t) {
            case STRING  -> new Literal.Str(v.asText());
            case INT     -> new Literal.Int64(v.asLong());
            case DECIMAL -> new Literal.Decimal(v.asText());
            case BOOL    -> new Literal.Bool(v.asBoolean());
            case DATE, TIMESTAMP, NULL, RELATIVE -> throw new IllegalArgumentException(
                    where + " constant type \"" + t.wire() + "\" is not allowed in a model "
                    + "expression; use string / int / decimal / bool.");
        };
    }

    private static String wireNames() {
        List<String> out = new ArrayList<>();
        for (Fn f : Fn.values()) out.add(f.wire());
        return out.toString();
    }

    private static String text(JsonNode n, String f, String dflt) {
        JsonNode x = n.get(f);
        return (x == null || x.isNull()) ? dflt : x.asText();
    }
}
