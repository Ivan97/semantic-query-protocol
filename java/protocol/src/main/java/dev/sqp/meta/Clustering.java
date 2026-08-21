package dev.sqp.meta;

import dev.sqp.model.FieldKind;
import dev.sqp.model.Predicate;
import dev.sqp.model.Projection;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 谓词在<b>哪一层</b>求值：原始行上（WHERE），还是聚合结果上（HAVING）。
 *
 * <p>这是个<b>语义判定，不是翻译细节</b>，所以它属于协议层。此前它只存在于
 * {@code SqlBuilder} 里 —— 于是校验器想问同一个问题时无处可问（协议层不依赖
 * 引擎层），只能各写一份。一条规则两份实现，是这个仓库反复在修的那类问题。
 *
 * <p>现在只有一份：{@code SqlBuilder} 与控制台的 AST 视图都委托到这里，
 * 校验器也读它。判定变了，三处一起变。
 *
 * <p><b>由字段性质推导，不由调用方标记。</b>让调用方标记就必然出现
 * 「标记与实际不符」的冲突，而冲突时以谁为准是讲不清楚的。
 */
public final class Clustering {

    private Clustering() {}

    /**
     * 这个谓词整体落 HAVING 吗。
     *
     * <p>任一子句触及度量，整棵子树就得在聚合之后求值 —— 因为 OR / NOT
     * 没法把两层拆开。顶层 AND 是唯一能拆的结构，由 {@link #conjuncts} 负责。
     */
    public static boolean landsInHaving(Predicate p, ModelSpec model) {
        return switch (p) {
            case Predicate.And a -> a.operands().stream().anyMatch(c -> landsInHaving(c, model));
            case Predicate.Or o -> o.operands().stream().anyMatch(c -> landsInHaving(c, model));
            case Predicate.Not n -> landsInHaving(n.operand(), model);
            case Predicate.Leaf l -> model.field(l.field())
                    .map(f -> f.kind() == FieldKind.MEASURE).orElse(false);
        };
    }

    /**
     * 查询实际的分组键集合。
     *
     * <p><b>分过桶的维度投影不算</b>：{@code order_time:month} 分组的是
     * {@code DATE_FORMAT(order_time, '%Y-%m-01')} 这个表达式，不是 {@code order_time}
     * 这一列。在 HAVING 里引用裸列名，两个引擎都会报「不在 GROUP BY 里」。
     *
     * <p>时间抽取（{@code order_time:monthOfYear}）同理，而且更甚 ——
     * 分组的是 {@code MONTH(order_time)}，连类型都不是原来那个。
     * 所以判据是「有没有分桶」而不是「有没有粒度」。
     */
    public static Set<String> groupingKeys(List<Projection> select) {
        Set<String> out = new LinkedHashSet<>();
        for (Projection p : select) {
            if (p instanceof Projection.Dimension d && !d.isBucketed()) {
                out.add(d.field());
            }
        }
        return out;
    }
}
