package dev.sqp.console;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sqp.meta.*;
import dev.sqp.model.Agg;

import java.util.TreeSet;

/**
 * ModelSpec → JSON。
 *
 * <p>输出形状与 {@code conformance/model.*.json} 保持一致，另外补上解析后的
 * 引擎画像 —— 前端要靠 {@code allowedOps} 决定渲染哪些筛选控件，
 * 靠 {@code capabilities} 决定禁用哪些。这一份声明同时是安全边界与 UI 契约。
 */
final class ModelJson {

    private ModelJson() {}

    static ObjectNode of(ModelSpec m, boolean executable, boolean engineDeclared) {
        ObjectNode out = Json.obj();
        out.put("name", m.name());
        Json.putOrNull(out, "displayName", m.displayName());
        out.put("weekStart", m.weekStart() == null ? "monday" : m.weekStart().name().toLowerCase());

        // grain 【出现在这里】—— 与 physical / rowFilter 相反。
        // 它是建模声明不是存储细节：调用方需要它才说得清 countDistinct
        // 里「一个」是什么，而它不泄漏任何物理信息（用的是字段名）。
        com.fasterxml.jackson.databind.node.ArrayNode grain = out.putArray("grain");
        m.grain().forEach(grain::add);
        out.put("executable", executable);

        if (m.hasEngine()) out.set("engine", engine(m.engine()));
        else out.putNull("engine");

        // 模型文件自己声明了引擎画像，还是控制台按当前方言注入的？
        // 不说清楚的话，界面会把「注入的画像」当成模型的声明，
        // 于是「无画像 → 能力检查整体关闭」这个真实行为就再也演示不出来了
        out.put("engineDeclared", engineDeclared);

        ArrayNode fields = out.putArray("fields");
        for (FieldSpec f : m.fields()) fields.add(field(f));

        ArrayNode ops = out.putArray("operators");
        for (OperatorSpec o : m.operators()) {
            ObjectNode n = ops.addObject();
            n.put("name", o.name());
            n.put("arity", o.arity());
            ArrayNode types = n.putArray("valueTypes");
            o.valueTypes().forEach(t -> types.add(t.name().toLowerCase()));
            Json.putOrNull(n, "description", o.description());
        }

        Limits l = m.limits();
        if (l == null) out.putNull("limits");
        else {
            ObjectNode n = out.putObject("limits");
            n.put("maxSize", l.maxSize());
            n.put("maxOffset", l.maxOffset());
            n.put("timeoutMs", l.timeoutMs());
            n.put("maxBytesScanned", l.maxBytesScanned());
        }

        // physical 段【不出现在这里】。docs/dialect.md ④ 写死了：
        // 「physical 段和 rowFilter 一样，不出现在 GetModel 的响应里 ——
        //   客户端不该知道底下是哪张表、哪个分区列」。
        //
        // 但前端确实需要知道「哪些字段必须被过滤」，否则它没法在用户点执行之前
        // 提示分区裁剪要求。所以给出的是【能力性描述】：只回语义字段名，
        // 不回物理表名、列名、格式。要什么给什么，不多给。
        ArrayNode required = out.putArray("partitionFilterRequired");
        PhysicalBinding p = m.physical();
        if (p != null) {
            for (PartitionKey k : p.partitionKeys()) {
                if (k.required()) required.add(k.field());
            }
        }

        // 行级安全是否声明在模型上。不暴露谓词本身 —— 那是策略细节，
        // 但「有没有」必须让前端知道，否则 SQL 预览里凭空多出来的条件无从解释
        out.put("hasRowFilter", m.rowFilter() != null);
        return out;
    }

    private static ObjectNode field(FieldSpec f) {
        ObjectNode n = Json.obj();
        n.put("name", f.name());
        n.put("kind", f.kind().name().toLowerCase());
        n.put("type", f.type().name().toLowerCase());
        Json.putOrNull(n, "displayName", f.displayName());
        Json.putOrNull(n, "unit", f.unit());
        n.put("selectable", f.selectable());
        n.put("filterable", f.filterable());
        n.put("groupable", f.groupable());
        n.put("temporal", f.temporal());

        // 排序后输出：集合的迭代顺序不该泄漏成 UI 上的按钮顺序抖动
        ArrayNode ops = n.putArray("allowedOps");
        new TreeSet<>(f.allowedOps()).forEach(ops::add);

        ArrayNode aggs = n.putArray("allowedAggs");
        new TreeSet<>(f.allowedAggs().stream().map(a -> a.name().toLowerCase()).toList())
                .forEach(aggs::add);

        Agg d = f.defaultAgg();
        Json.putOrNull(n, "defaultAgg", d == null ? null : d.name().toLowerCase());
        return n;
    }

    static ObjectNode engine(EngineSpec e) {
        ObjectNode n = Json.obj();
        Json.putOrNull(n, "family", e.family());

        ObjectNode caps = n.putObject("capabilities");
        // 把【所有】能力都列出来，未声明的显式写成 unsupported。
        // 只输出声明过的那些，会让前端把「没声明」误当成「没这个概念」——
        // 而协议规定未声明即不支持，是默认拒绝，不是未知。
        for (Capability c : Capability.values()) {
            CapabilitySupport s = e.capabilities().get(c);
            caps.put(c.wire(), (s == null ? CapabilitySupport.UNSUPPORTED : s).wire());
        }

        ArrayNode hints = n.putArray("hints");
        for (HintSpec h : e.hints()) {
            ObjectNode hn = hints.addObject();
            hn.put("name", h.name());
            hn.put("type", h.type());
            if (h.min() == null) hn.putNull("min"); else hn.put("min", h.min());
            if (h.max() == null) hn.putNull("max"); else hn.put("max", h.max());
            ArrayNode vals = hn.putArray("values");
            h.values().forEach(vals::add);
            Json.putOrNull(hn, "unit", h.unit());
            Json.putOrNull(hn, "description", h.description());
        }
        return n;
    }
}
