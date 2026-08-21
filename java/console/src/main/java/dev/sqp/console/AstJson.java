package dev.sqp.console;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.*;
import dev.sqp.sql.SqlBuilder;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 把校验后的 {@link Query} 渲染成一棵可视化的语法树。
 *
 * <p>每个节点带 {@code pointer} —— 与 {@code violations[].target} 同一个坐标系，
 * 因此「错误定位」和「点树反查控件」用的是同一套机制，不是两套。
 *
 * <p>这个视图最值得看的是 {@code clause}：一个谓词落 WHERE 还是 HAVING，
 * 是<b>由字段是不是聚合结果推导出来的，不由调用方标记</b>。判定直接调
 * {@link SqlBuilder#landsInHaving} —— 在这里重写一遍规则，就等于给自己埋一个
 * 「树上说 WHERE、生成的 SQL 里是 HAVING」的漂移。
 */
final class AstJson {

    private AstJson() {}

    static ObjectNode of(Query q, ModelSpec model) {
        ObjectNode root = node("Query", q.model(), "", null);
        ArrayNode children = root.putArray("children");

        children.add(select(q, model));
        if (q.where() != null) children.add(where(q.where(), model));
        if (q.orderBy() != null && !q.orderBy().isEmpty()) children.add(orderBy(q));
        if (q.page() != null) children.add(page(q.page()));
        if (q.context() != null) children.add(context(q.context()));
        if (q.options() != null) children.add(options(q.options()));
        return root;
    }

    // ---------------------------------------------------------------- select

    private static ObjectNode select(Query q, ModelSpec model) {
        ObjectNode n = node("Select", q.select().size() + " 列", "/select", null);
        ArrayNode kids = n.putArray("children");

        for (int i = 0; i < q.select().size(); i++) {
            Projection p = q.select().get(i);
            String ptr = "/select/" + i;
            switch (p) {
                case Projection.Dimension d -> {
                    // 截断与抽取互斥，标签里只会出现一个。datePart 用 wire() 而不是
                    // name().toLowerCase() —— 后者会给出 month_of_year，不是协议里的名字
                    String bucket = d.granularity() != null ? d.granularity().wire()
                            : d.datePart() != null ? d.datePart().wire() : null;
                    String label = bucket == null
                            ? d.field() + " AS " + d.as()
                            : d.field() + "[" + bucket + "] AS " + d.as();
                    ObjectNode dn = node("Dimension", label, ptr, null);
                    annotate(dn, model, d.field());
                    ObjectNode detail = dn.putObject("detail");
                    detail.put("as", d.as());
                    Json.putOrNull(detail, "granularity",
                            d.granularity() == null ? null : d.granularity().wire());
                    Json.putOrNull(detail, "datePart",
                            d.datePart() == null ? null : d.datePart().wire());
                    dn.putArray("children");
                    kids.add(dn);
                }
                case Projection.Measure m -> {
                    Agg agg = aggOf(m, model);
                    ObjectNode mn = node("Measure",
                            agg.name() + "(" + m.measure() + ") AS " + m.as(), ptr, null);
                    annotate(mn, model, m.measure());
                    ObjectNode detail = mn.putObject("detail");
                    detail.put("as", m.as());
                    detail.put("agg", agg.name().toLowerCase());
                    detail.put("aggExplicit", m.agg() != null);
                    detail.put("scope", m.scope() == null ? "page" : m.scope().name().toLowerCase());
                    ArrayNode mkids = mn.putArray("children");
                    if (m.where() != null) {
                        // filtered measure 的内层条件作用在【原始行】上，
                        // 因此它既不是 WHERE 也不是 HAVING —— 标成 CASE
                        mkids.add(predicate(m.where(), ptr + "/where", model, "CASE"));
                    }
                    kids.add(mn);
                }
            }
        }
        return n;
    }

    private static Agg aggOf(Projection.Measure m, ModelSpec model) {
        if (m.agg() != null) return m.agg();
        FieldSpec f = model.field(m.measure()).orElse(null);
        if (f != null && f.defaultAgg() != null) return f.defaultAgg();
        return Agg.SUM;
    }

    // ----------------------------------------------------------------- where

    private static ObjectNode where(Predicate p, ModelSpec model) {
        ObjectNode n = node("Where", "过滤条件", "/where", null);
        ArrayNode kids = n.putArray("children");
        kids.add(predicate(p, "/where", model, null));
        return n;
    }

    /**
     * @param clause 已确定的子句归属；传 null 表示「在这一层现算」。
     *               顶层 AND 会被逐个拆开分别归属 —— 与 SqlBuilder.split 同构。
     */
    private static ObjectNode predicate(Predicate p, String ptr, ModelSpec model, String clause) {
        // AND 是被拆分的容器，它自己不属于任何子句；子节点各自归属。
        // 嵌套的 AND 同样会被递归拆开，这一点必须跟着 split 走。
        boolean splitHere = clause == null && p instanceof Predicate.And;
        String effective = clause;
        if (clause == null && !(p instanceof Predicate.And)) {
            effective = SqlBuilder.landsInHaving(p, model) ? "HAVING" : "WHERE";
        }

        ObjectNode n = switch (p) {
            case Predicate.And a -> {
                ObjectNode x = node("And", "AND · " + a.operands().size() + " 项", ptr, effective);
                ArrayNode kids = x.putArray("children");
                for (int i = 0; i < a.operands().size(); i++) {
                    kids.add(predicate(a.operands().get(i), ptr + "/operands/" + i, model,
                            splitHere ? null : effective));
                }
                yield x;
            }
            case Predicate.Or o -> {
                ObjectNode x = node("Or", "OR · " + o.operands().size() + " 项", ptr, effective);
                ArrayNode kids = x.putArray("children");
                for (int i = 0; i < o.operands().size(); i++) {
                    kids.add(predicate(o.operands().get(i), ptr + "/operands/" + i, model, effective));
                }
                yield x;
            }
            case Predicate.Not nt -> {
                ObjectNode x = node("Not", "NOT", ptr, effective);
                x.putArray("children").add(predicate(nt.operand(), ptr + "/operand", model, effective));
                yield x;
            }
            case Predicate.Comparison c -> {
                ObjectNode x = leaf("Comparison",
                        c.field() + " " + symbol(c.op()) + " " + render(c.value()),
                        ptr, effective, model, c.field());
                ObjectNode d = x.putObject("detail");
                d.put("op", c.op().name().toLowerCase());
                d.set("literal", literal(c.value()));
                yield x;
            }
            case Predicate.InList in -> {
                String vals = in.values().stream().map(AstJson::render)
                        .collect(Collectors.joining(", "));
                ObjectNode x = leaf("InList",
                        in.field() + (in.negated() ? " NOT IN (" : " IN (") + vals + ")",
                        ptr, effective, model, in.field());
                ObjectNode d = x.putObject("detail");
                d.put("negated", in.negated());
                ArrayNode arr = d.putArray("literals");
                in.values().forEach(v -> arr.add(literal(v)));
                yield x;
            }
            case Predicate.Between b -> {
                ObjectNode x = leaf("Between", b.field() + " ∈ " + interval(b),
                        ptr, effective, model, b.field());
                ObjectNode d = x.putObject("detail");
                // 显式无界与「没写」是两回事，树上必须能分辨
                d.put("lowerUnbounded", b.lower() instanceof Bound.Unbounded);
                d.put("upperUnbounded", b.upper() instanceof Bound.Unbounded);
                d.put("lowerInclusive", b.lowerInclusive());
                d.put("upperInclusive", b.upperInclusive());
                if (b.lower() instanceof Bound.Value lv) d.set("lower", literal(lv.literal()));
                else d.putNull("lower");
                if (b.upper() instanceof Bound.Value uv) d.set("upper", literal(uv.literal()));
                else d.putNull("upper");
                yield x;
            }
            case Predicate.NullCheck nc -> {
                ObjectNode x = leaf("NullCheck",
                        nc.field() + (nc.negated() ? " IS NOT NULL" : " IS NULL"),
                        ptr, effective, model, nc.field());
                x.putObject("detail").put("negated", nc.negated());
                yield x;
            }
            case Predicate.TextMatch t -> {
                ObjectNode x = leaf("TextMatch",
                        t.field() + " " + t.op().wire() + " '" + t.pattern() + "'",
                        ptr, effective, model, t.field());
                ObjectNode d = x.putObject("detail");
                d.put("op", t.op().wire());
                d.put("pattern", t.pattern());
                Json.putOrNull(d, "escape", t.escape());
                d.put("ignoreCase", t.ignoreCase());
                yield x;
            }
            case Predicate.Extension e -> {
                String args = e.args().stream().map(AstJson::render)
                        .collect(Collectors.joining(", "));
                ObjectNode x = leaf("Extension", e.field() + " " + e.op() + "(" + args + ")",
                        ptr, effective, model, e.field());
                ObjectNode d = x.putObject("detail");
                d.put("op", e.op());
                ArrayNode arr = d.putArray("args");
                e.args().forEach(v -> arr.add(literal(v)));
                yield x;
            }
        };
        if (!n.has("children")) n.putArray("children");
        return n;
    }

    // -------------------------------------------------------- 其余顶层子句

    private static ObjectNode orderBy(Query q) {
        ObjectNode n = node("OrderBy", q.orderBy().size() + " 项", "/orderBy", null);
        ArrayNode kids = n.putArray("children");
        List<OrderBy> terms = q.orderBy();
        for (int i = 0; i < terms.size(); i++) {
            OrderBy o = terms.get(i);
            String label = o.ref() + " " + o.direction().name()
                    + (o.nulls() == null ? "" : " NULLS " + o.nulls().name());
            ObjectNode t = node("OrderTerm", label, "/orderBy/" + i, null);
            ObjectNode d = t.putObject("detail");
            d.put("ref", o.ref());
            d.put("direction", o.direction().name().toLowerCase());
            Json.putOrNull(d, "nulls", o.nulls() == null ? null : o.nulls().name().toLowerCase());
            t.putArray("children");
            kids.add(t);
        }
        return n;
    }

    private static ObjectNode page(Page p) {
        String label = "LIMIT " + p.limit() + (p.cursor() == null ? "" : " · 带游标");
        ObjectNode n = node("Page", label, "/page", null);
        ObjectNode d = n.putObject("detail");
        d.put("limit", p.limit());
        // 游标对调用方是不透明的，树上也只显示「有」，不解析内容
        Json.putOrNull(d, "cursor", p.cursor());
        n.putArray("children");
        return n;
    }

    private static ObjectNode context(RequestContext c) {
        ObjectNode n = node("Context",
                c.tenant() + " / " + c.actor() + " / " + c.purpose(), "/context", null);
        ObjectNode d = n.putObject("detail");
        Json.putOrNull(d, "tenant", c.tenant());
        Json.putOrNull(d, "actor", c.actor());
        Json.putOrNull(d, "purpose", c.purpose());
        n.putArray("children");
        return n;
    }

    private static ObjectNode options(QueryOptions o) {
        ObjectNode n = node("Options", o.hints().isEmpty()
                ? "无提示" : o.hints().size() + " 项提示", "/options", null);
        ObjectNode d = n.putObject("detail");
        d.put("waitMs", o.waitMs());
        d.put("timeoutMs", o.timeoutMs());
        ObjectNode hints = d.putObject("hints");
        o.hints().forEach((k, v) -> hints.put(k, renderHint(v)));
        n.putArray("children");
        return n;
    }

    private static String renderHint(HintValue v) {
        return switch (v) {
            case HintValue.Int64 i -> String.valueOf(i.v());
            case HintValue.Bool b -> String.valueOf(b.v());
            case HintValue.Str s -> s.v();
        };
    }

    // ------------------------------------------------------------------ 工具

    private static ObjectNode node(String kind, String label, String pointer, String clause) {
        ObjectNode n = Json.obj();
        n.put("node", kind);
        n.put("label", label);
        n.put("pointer", pointer);
        n.putNull("field");
        n.putNull("fieldKind");
        n.putNull("valueType");
        Json.putOrNull(n, "clause", clause);
        return n;
    }

    private static ObjectNode leaf(String kind, String label, String pointer,
                                   String clause, ModelSpec model, String field) {
        ObjectNode n = node(kind, label, pointer, clause);
        annotate(n, model, field);
        return n;
    }

    /** 挂上字段的语义信息。字段不在模型里时保持 null —— 那种情况校验期就该拦住了。 */
    private static void annotate(ObjectNode n, ModelSpec model, String field) {
        n.put("field", field);
        model.field(field).ifPresent(f -> {
            n.put("fieldKind", f.kind().name().toLowerCase());
            n.put("valueType", f.type().name().toLowerCase());
        });
    }

    private static String interval(Predicate.Between b) {
        String lo = b.lower() instanceof Bound.Value lv ? render(lv.literal()) : "-∞";
        String hi = b.upper() instanceof Bound.Value uv ? render(uv.literal()) : "+∞";
        return (b.lowerInclusive() ? "[" : "(") + lo + ", " + hi + (b.upperInclusive() ? "]" : ")");
    }

    private static String symbol(CompareOp op) {
        return switch (op) {
            case EQ -> "="; case NE -> "≠"; case GT -> ">";
            case GTE -> "≥"; case LT -> "<"; case LTE -> "≤";
        };
    }

    private static String render(Literal l) {
        return switch (l) {
            case Literal.Str s -> "'" + s.v() + "'";
            case Literal.Int64 i -> String.valueOf(i.v());
            case Literal.Decimal d -> d.v();
            case Literal.Bool b -> String.valueOf(b.v());
            case Literal.Date d -> d.v();
            case Literal.Timestamp t -> t.v();
            case Literal.Null n -> "null";
            case Literal.Relative r -> r.expr() + "@" + r.anchor();
        };
    }

    /** 字面量连同类型标签一起给出 —— decimal 用字符串承载是协议的刻意选择。 */
    private static ObjectNode literal(Literal l) {
        ObjectNode n = Json.obj();
        switch (l) {
            case Literal.Str s -> { n.put("t", "string"); n.put("v", s.v()); }
            case Literal.Int64 i -> { n.put("t", "int"); n.put("v", i.v()); }
            case Literal.Decimal d -> { n.put("t", "decimal"); n.put("v", d.v()); }
            case Literal.Bool b -> { n.put("t", "bool"); n.put("v", b.v()); }
            case Literal.Date d -> { n.put("t", "date"); n.put("v", d.v()); }
            case Literal.Timestamp t -> { n.put("t", "timestamp"); n.put("v", t.v()); }
            case Literal.Null ignored -> { n.put("t", "null"); n.putNull("v"); }
            case Literal.Relative r -> {
                n.put("t", "relative");
                n.put("v", r.expr());
                Json.putOrNull(n, "anchor", r.anchor());
                Json.putOrNull(n, "tz", r.tz());
            }
        }
        return n;
    }
}
