package dev.sqp.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sqp.model.*;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * {@link Query} → 规范形式 JSON。{@link QueryReader} 的反向。
 *
 * <p>协议此前只有读没有写，代价有三处，一处比一处实在：
 * <ol>
 *   <li>控制台的 explain 只能返回 AST 树，返回不了<b>加固后的查询</b> ——
 *       而「服务端到底会执行什么」正是这个协议最想让人看见的东西</li>
 *   <li>没有 round-trip 用例，也就没人证明过读取器与 AST 是<b>无损</b>的</li>
 *   <li>{@code queryHash} 号称「规范形式的确定性指纹」，实际算的是
 *       Java record 的 {@code toString()} 拼接 —— 换个语言、甚至只是给 record
 *       改个字段名，指纹就变了。而那个值是拿来做结果缓存与幂等键的</li>
 * </ol>
 *
 * <h2>「规范」的定义</h2>
 *
 * <p>不是「随便一种能读回来的写法」，而是<b>确定性的</b>：语义相同的查询
 * 必须写出逐字节相同的 JSON。具体是三条：
 * <ul>
 *   <li><b>键序固定</b>，与 {@code schema/query.schema.json} 的声明顺序一致</li>
 *   <li><b>可省的就省</b> —— 空的 orderBy / page / options 不出现。
 *       但<b>语义上可选、值上有意义</b>的一律写出来（{@code ignoreCase}、
 *       {@code lowerInclusive}），因为「没写」和「写了 false」在协议里
 *       是同一个意思，而指纹不能依赖调用方写没写</li>
 *   <li><b>hints 按名字排序</b> —— Map 的迭代顺序不该泄漏成指纹的一部分</li>
 * </ul>
 *
 * <p>正确性的判据是现成的：紧凑绑定脱糖出来的规范形式（
 * {@code conformance/compact-cases.json} 里的 {@code canonical}）必须是这个
 * writer 的<b>不动点</b> —— {@code write(read(canonical)) == canonical}。
 * 那 12 条向量此前就在，两个语言都已经对着它们跑绿。
 */
public final class QueryWriter {

    private static final ObjectMapper M = new ObjectMapper();

    private QueryWriter() {}

    public static ObjectNode write(Query q) {
        ObjectNode out = M.createObjectNode();
        out.put("model", q.model());

        ArrayNode select = out.putArray("select");
        for (Projection p : q.select()) select.add(projection(p));

        if (q.where() != null) out.set("where", predicate(q.where()));

        if (q.orderBy() != null && !q.orderBy().isEmpty()) {
            ArrayNode ob = out.putArray("orderBy");
            for (OrderBy o : q.orderBy()) {
                ObjectNode n = ob.addObject();
                n.put("ref", o.ref());
                if (o.direction() != null) n.put("direction", o.direction().wire());
                if (o.nulls() != null) n.put("nulls", o.nulls().wire());
            }
        }

        Page page = q.page();
        if (page != null && (page.limit() > 0 || page.cursor() != null)) {
            ObjectNode n = out.putObject("page");
            if (page.limit() > 0) n.put("limit", page.limit());
            if (page.cursor() != null) n.put("cursor", page.cursor());
        }

        RequestContext c = q.context();
        if (c != null) {
            ObjectNode n = out.putObject("context");
            n.put("tenant", c.tenant());
            n.put("actor", c.actor());
            n.put("purpose", c.purpose());
        }

        QueryOptions o = q.options();
        if (o != null && (o.waitMs() > 0 || o.timeoutMs() > 0 || o.maxBytesScanned() > 0
                || (o.hints() != null && !o.hints().isEmpty()))) {
            ObjectNode n = out.putObject("options");
            if (o.waitMs() > 0) n.put("waitMs", o.waitMs());
            if (o.timeoutMs() > 0) n.put("timeoutMs", o.timeoutMs());
            if (o.maxBytesScanned() > 0) n.put("maxBytesScanned", o.maxBytesScanned());
            if (o.hints() != null && !o.hints().isEmpty()) {
                ObjectNode h = n.putObject("hints");
                // 按名字排序：Map 的迭代顺序不该泄漏成指纹的一部分
                for (Map.Entry<String, HintValue> e : new TreeMap<>(o.hints()).entrySet()) {
                    switch (e.getValue()) {
                        case HintValue.Int64 i -> h.put(e.getKey(), i.v());
                        case HintValue.Bool b -> h.put(e.getKey(), b.v());
                        case HintValue.Str s -> h.put(e.getKey(), s.v());
                    }
                }
            }
        }
        return out;
    }

    /**
     * 确定性紧凑序列化 —— 指纹算的就是这个串。
     *
     * <p>Jackson 的 {@code ObjectNode} 保持插入顺序，而插入顺序由本类固定，
     * 所以这个串对语义相同的查询是逐字节相同的。
     */
    public static String canonicalString(Query q) {
        return write(q).toString();
    }

    // ---------------------------------------------------------------- 投影

    private static ObjectNode projection(Projection p) {
        ObjectNode n = M.createObjectNode();
        switch (p) {
            case Projection.Dimension d -> {
                n.put("kind", "dimension");
                n.put("field", d.field());
                if (d.granularity() != null) n.put("granularity", d.granularity().wire());
                if (d.datePart() != null) n.put("datePart", d.datePart().wire());
                if (d.fill() != null) {
                    ObjectNode f = n.putObject("fill");
                    if (d.fill().mode() != null) f.put("mode", d.fill().mode().wire());
                    if (d.fill().range() != null) f.put("range", d.fill().range().wire());
                }
                n.put("as", d.as());
            }
            case Projection.Measure m -> {
                n.put("kind", "measure");
                n.put("measure", m.measure());
                if (m.agg() != null) n.put("agg", m.agg().wire());
                if (m.where() != null) n.set("where", predicate(m.where()));
                if (m.compare() != null) {
                    ObjectNode c = n.putObject("compare");
                    if (c != null && m.compare().offset() != null) {
                        c.put("offset", m.compare().offset());
                    }
                    if (!m.compare().forward()) c.put("forward", false);
                    if (m.compare().output() != null) c.put("output", m.compare().output().wire());
                }
                if (m.scope() != null && m.scope() != Scope.PAGE) n.put("scope", m.scope().wire());
                n.put("as", m.as());
            }
        }
        return n;
    }

    // ---------------------------------------------------------------- 谓词

    private static JsonNode predicate(Predicate p) {
        ObjectNode n = M.createObjectNode();
        switch (p) {
            case Predicate.And a -> {
                n.put("type", "and");
                operands(n, a.operands());
            }
            case Predicate.Or o -> {
                n.put("type", "or");
                operands(n, o.operands());
            }
            case Predicate.Not not -> {
                n.put("type", "not");
                n.set("operand", predicate(not.operand()));
            }
            case Predicate.Comparison c -> {
                n.put("type", c.op().wire());
                n.put("field", c.field());
                n.set("value", literal(c.value()));
            }
            case Predicate.InList in -> {
                n.put("type", in.negated() ? "notIn" : "in");
                n.put("field", in.field());
                ArrayNode vs = n.putArray("values");
                for (Literal l : in.values()) vs.add(literal(l));
            }
            case Predicate.Between b -> {
                n.put("type", "between");
                n.put("field", b.field());
                // lower / upper 两个键【都必须写】，即使是无界 —— 协议里
                // 「键缺失」与「显式无界」是两件事，缺一个就换了个意思
                n.set("lower", bound(b.lower()));
                n.set("upper", bound(b.upper()));
                n.put("lowerInclusive", b.lowerInclusive());
                n.put("upperInclusive", b.upperInclusive());
            }
            case Predicate.NullCheck nc -> {
                n.put("type", nc.negated() ? "isNotNull" : "isNull");
                n.put("field", nc.field());
            }
            case Predicate.TextMatch t -> {
                n.put("type", t.op().wire());
                n.put("field", t.field());
                n.put("pattern", t.pattern());
                if (t.escape() != null) n.put("escape", t.escape());
                n.put("ignoreCase", t.ignoreCase());
            }
            case Predicate.Extension e -> {
                n.put("type", e.op());
                n.put("field", e.field());
                ArrayNode args = n.putArray("args");
                for (Literal l : e.args()) args.add(literal(l));
            }
        }
        return n;
    }

    private static void operands(ObjectNode n, List<Predicate> ops) {
        ArrayNode arr = n.putArray("operands");
        for (Predicate c : ops) arr.add(predicate(c));
    }

    private static JsonNode bound(Bound b) {
        return switch (b) {
            case Bound.Value v -> literal(v.literal());
            // 显式无界写成 null —— 与「这个键不存在」区分开
            case Bound.Unbounded u -> M.nullNode();
        };
    }

    // -------------------------------------------------------------- 字面量

    private static JsonNode literal(Literal l) {
        ObjectNode n = M.createObjectNode();
        switch (l) {
            case Literal.Str s -> { n.put("t", "string"); n.put("v", s.v()); }
            // int 是 JSON number；decimal 刻意是字符串 —— JSON number 是
            // IEEE double，金额过一遍必丢精度
            case Literal.Int64 i -> { n.put("t", "int"); n.put("v", i.v()); }
            case Literal.Decimal d -> { n.put("t", "decimal"); n.put("v", d.v()); }
            case Literal.Bool b -> { n.put("t", "bool"); n.put("v", b.v()); }
            case Literal.Date d -> { n.put("t", "date"); n.put("v", d.v()); }
            case Literal.Timestamp t -> { n.put("t", "timestamp"); n.put("v", t.v()); }
            case Literal.Null ignored -> { n.put("t", "null"); n.putNull("v"); }
            case Literal.Relative r -> {
                n.put("t", "relative");
                n.put("v", r.expr());
                if (r.anchor() != null) n.put("anchor", r.anchor());
                if (r.tz() != null) n.put("tz", r.tz());
            }
        }
        return n;
    }
}
