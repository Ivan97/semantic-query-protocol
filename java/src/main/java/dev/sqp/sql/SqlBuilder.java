package dev.sqp.sql;

import dev.sqp.meta.*;
import dev.sqp.model.*;

import java.math.BigDecimal;
import java.util.*;

/**
 * 把校验通过的 {@link Query} 生成 SQL。
 *
 * <p>拿到的查询已经<b>校验通过且已加固</b> —— 字段存在、运算符被允许、
 * 引擎能力足够、分区已裁剪。因此这里不做任何安全检查，只做翻译。
 *
 * <p>两条不变量：
 * <ul>
 *   <li><b>每一个字面量都变成 {@code ?} 并进入参数列表</b>，绝不拼进 SQL 文本</li>
 *   <li>列名来自模型，不来自请求 —— 请求里的 field 是<b>语义名</b>，
 *       经模型解析后才得到物理列名</li>
 * </ul>
 *
 * <p>参考实现的边界：WHERE / HAVING 的拆分只处理顶层 AND；不生成 compare、
 * fill、scope=all 对应的窗口函数（本仓库两个方言都把这三项声明为 unsupported，
 * 校验期就已拒绝，因此这里永远见不到）。
 */
public final class SqlBuilder {

    private final Dialect dialect;

    public SqlBuilder(Dialect dialect) {
        this.dialect = Objects.requireNonNull(dialect);
    }

    public SqlStatement build(Query q, ModelSpec model) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder();

        List<String> groupBy = new ArrayList<>();
        sql.append("SELECT ").append(selectList(q, model, groupBy, params));
        sql.append("\n  FROM ").append(table(model));

        // WHERE / HAVING 由字段性质推导，不由调用方标记
        List<Predicate> wheres = new ArrayList<>();
        List<Predicate> havings = new ArrayList<>();
        split(q.where(), model, groupBy, wheres, havings);

        if (!wheres.isEmpty()) {
            sql.append("\n WHERE ").append(join(wheres, model, params));
        }
        if (!groupBy.isEmpty()) {
            sql.append("\n GROUP BY ").append(String.join(", ", groupBy));
        }
        if (!havings.isEmpty()) {
            sql.append("\nHAVING ").append(join(havings, model, params));
        }
        if (!q.orderBy().isEmpty()) {
            List<String> terms = new ArrayList<>();
            for (OrderBy o : q.orderBy()) {
                terms.add(dialect.orderTerm(dialect.quote(o.ref()), o.direction(), o.nulls()));
            }
            sql.append("\n ORDER BY ").append(String.join(", ", terms));
        }
        String page = dialect.pagination(q.page(), params);
        if (!page.isEmpty()) sql.append("\n ").append(page);

        return new SqlStatement(dialect.preamble(q.options().hints()), sql.toString(), params);
    }

    // ---------------------------------------------------------------- select

    private String selectList(Query q, ModelSpec model, List<String> groupBy, List<Object> params) {
        List<String> cols = new ArrayList<>();
        for (Projection p : q.select()) {
            switch (p) {
                case Projection.Dimension d -> {
                    String expr = column(model, d.field());
                    if (d.granularity() != null) {
                        expr = dialect.truncate(expr, d.granularity(), model.weekStart());
                    }
                    groupBy.add(expr);
                    cols.add(expr + " AS " + dialect.quote(d.as()));
                }
                case Projection.Measure m -> {
                    FieldSpec spec = model.field(m.measure()).orElseThrow();
                    Agg agg = m.agg() != null ? m.agg()
                            : (spec.defaultAgg() != null ? spec.defaultAgg() : Agg.SUM);
                    String inner = column(model, m.measure());
                    if (m.where() != null) {
                        // filtered measure —— SUM(CASE WHEN ... END)
                        inner = "CASE WHEN " + predicate(m.where(), model, params)
                                + " THEN " + inner + " END";
                    }
                    cols.add(dialect.aggregate(agg, inner) + " AS " + dialect.quote(m.as()));
                }
            }
        }
        return String.join(", ", cols);
    }

    private String table(ModelSpec model) {
        String t = model.physical() != null && model.physical().table() != null
                ? model.physical().table() : model.name();
        return t.contains(".") ? t : dialect.quote(t);
    }

    /**
     * 语义字段名 → 物理列名。
     *
     * <p>分区字段走 {@link PartitionKey#column()}，其余按同名映射。
     * <b>列名永远来自模型，不来自请求</b>。
     */
    private String column(ModelSpec model, String field) {
        PartitionKey pk = partitionKey(model, field);
        return dialect.quote(pk != null && !pk.column().isEmpty() ? pk.column() : field);
    }

    private static PartitionKey partitionKey(ModelSpec model, String field) {
        if (model.physical() == null) return null;
        for (PartitionKey k : model.physical().partitionKeys()) {
            if (k.field().equals(field)) return k;
        }
        return null;
    }

    // ------------------------------------------------------- where / having

    /** 由字段是否为聚合结果推导，不由调用方标记 —— 标记就必然出现冲突。 */
    private void split(Predicate p, ModelSpec model, List<String> groupBy,
                       List<Predicate> wheres, List<Predicate> havings) {
        if (p == null) return;
        if (p instanceof Predicate.And a) {
            for (Predicate c : a.operands()) split(c, model, groupBy, wheres, havings);
            return;
        }
        (clustered(p, model) ? havings : wheres).add(p);
    }

    private boolean clustered(Predicate p, ModelSpec model) {
        return switch (p) {
            case Predicate.And a -> a.operands().stream().anyMatch(c -> clustered(c, model));
            case Predicate.Or o -> o.operands().stream().anyMatch(c -> clustered(c, model));
            case Predicate.Not n -> clustered(n.operand(), model);
            case Predicate.Leaf l -> model.field(l.field())
                    .map(f -> f.kind() == FieldKind.MEASURE).orElse(false);
        };
    }

    private String join(List<Predicate> ps, ModelSpec model, List<Object> params) {
        List<String> parts = new ArrayList<>();
        for (Predicate p : ps) parts.add(predicate(p, model, params));
        return String.join(" AND ", parts);
    }

    // ------------------------------------------------------------ predicate

    private String predicate(Predicate p, ModelSpec model, List<Object> params) {
        return switch (p) {
            case Predicate.And a -> a.operands().isEmpty() ? "1 = 1"
                    : "(" + joinWith(a.operands(), " AND ", model, params) + ")";
            case Predicate.Or o -> o.operands().isEmpty() ? "1 = 0"
                    : "(" + joinWith(o.operands(), " OR ", model, params) + ")";
            case Predicate.Not n -> "NOT (" + predicate(n.operand(), model, params) + ")";

            case Predicate.Comparison c -> column(model, c.field()) + " " + sqlOp(c.op())
                    + " " + bind(c.value(), model, c.field(), params);

            case Predicate.InList in -> {
                List<String> qs = new ArrayList<>();
                for (Literal l : in.values()) qs.add(bind(l, model, in.field(), params));
                yield column(model, in.field()) + (in.negated() ? " NOT IN (" : " IN (")
                        + String.join(", ", qs) + ")";
            }

            case Predicate.Between b -> {
                String col = column(model, b.field());
                List<String> parts = new ArrayList<>();
                if (b.lower() instanceof Bound.Value lv) {
                    parts.add(col + (b.lowerInclusive() ? " >= " : " > ")
                            + bind(lv.literal(), model, b.field(), params));
                }
                if (b.upper() instanceof Bound.Value uv) {
                    parts.add(col + (b.upperInclusive() ? " <= " : " < ")
                            + bind(uv.literal(), model, b.field(), params));
                }
                yield parts.size() == 1 ? parts.get(0) : "(" + String.join(" AND ", parts) + ")";
            }

            case Predicate.NullCheck nc -> column(model, nc.field())
                    + (nc.negated() ? " IS NOT NULL" : " IS NULL");

            case Predicate.TextMatch t -> {
                String col = column(model, t.field());
                params.add(pattern(t));
                yield col + " LIKE ?" + (t.escape() == null ? ""
                        : " ESCAPE " + literalEscape(t.escape()));
            }

            case Predicate.Extension e -> throw new UnsupportedOperationException(
                    "扩展运算符 " + e.op() + " 需要方言自行实现");
        };
    }

    private String joinWith(List<Predicate> ps, String sep, ModelSpec model, List<Object> params) {
        List<String> parts = new ArrayList<>();
        for (Predicate p : ps) parts.add(predicate(p, model, params));
        return String.join(sep, parts);
    }

    private static String pattern(Predicate.TextMatch t) {
        return switch (t.op()) {
            case LIKE -> t.pattern();
            case STARTS_WITH -> t.pattern() + "%";
            case ENDS_WITH -> "%" + t.pattern();
        };
    }

    /** 转义字符是单字符常量，且来自请求 —— 这里做白名单，绝不直接拼。 */
    private static String literalEscape(String e) {
        if (e.length() != 1 || "'\"".indexOf(e.charAt(0)) >= 0) {
            throw new IllegalArgumentException("invalid escape character");
        }
        return "'" + (e.equals("\\") ? "\\\\" : e) + "'";
    }

    private static String sqlOp(CompareOp op) {
        return switch (op) {
            case EQ -> "="; case NE -> "<>"; case GT -> ">";
            case GTE -> ">="; case LT -> "<"; case LTE -> "<=";
        };
    }

    /**
     * 绑定一个字面量。
     *
     * <p><b>永远返回 {@code ?}</b>，值进参数列表。这是注入免疫在这一层的落点：
     * 协议层保证「没有字段能承载 SQL 片段」，这里保证「没有值能进入 SQL 文本」。
     */
    private String bind(Literal l, ModelSpec model, String field, List<Object> params) {
        PartitionKey pk = partitionKey(model, field);
        if (pk != null) {
            params.add(dialect.formatPartitionValue(pk, l));
            return "?";
        }
        params.add(value(l, model));
        return "?";
    }

    private Object value(Literal l, ModelSpec model) {
        return switch (l) {
            case Literal.Str s -> s.v();
            case Literal.Int64 i -> i.v();
            case Literal.Decimal d -> new BigDecimal(d.v());
            case Literal.Bool b -> b.v();
            case Literal.Date d -> d.v();
            case Literal.Timestamp t -> t.v();
            case Literal.Null n -> null;
            // 相对时间在这里求值 —— 按 docs/semantics.md 的算法，在本地日历上加减
            case Literal.Relative r -> RelativeTimeEvaluator.toDate(r, model.weekStart()).toString();
        };
    }
}
