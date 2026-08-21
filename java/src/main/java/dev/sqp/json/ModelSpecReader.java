package dev.sqp.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.meta.*;
import dev.sqp.model.*;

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
        return new EngineSpec(text(e, "family", ""), caps, hs);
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
            physical = new PhysicalBinding(text(ph, "table", null), pks);
        }

        return new ModelSpec(text(n, "name", ""), text(n, "displayName", null),
                             fields, ops, limits, null, engine,
                             WeekStart.fromWire(text(n, "weekStart", "monday")), physical);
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
                Cluster.fromWire(text(f, "cluster", "auto")));
    }

    private static String text(JsonNode n, String f, String dflt) {
        JsonNode x = n.get(f);
        return (x == null || x.isNull()) ? dflt : x.asText();
    }
}
