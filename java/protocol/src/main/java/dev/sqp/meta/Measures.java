package dev.sqp.meta;

import dev.sqp.model.Agg;
import dev.sqp.model.Projection;

/**
 * 「这个度量投影实际用的是哪个聚合」—— <b>只写一处</b>。
 *
 * <p>顺序是：请求显式指定 &gt; 模型声明的 {@code defaultAgg} &gt; {@code SUM}。
 *
 * <p>抽出来是因为它现在有<b>两个读者</b>：SQL 生成器要用它决定写
 * {@code SUM(...)} 还是 {@code MAX(...)}，预聚合选表要用它判断这张表存没存那一列。
 *
 * <p>两边各写一份的话，最后那条 {@code SUM} 兜底是最容易漂的 ——
 * 选表以为查询要 {@code SUM}、生成器写成了别的，或者反过来。
 * 而结果是一个<b>算得出来的错数</b>，没有任何东西会报错。
 * 与 {@link Clustering#landsInHaving} 和 {@link Fanout#plan} 同一条理由。
 */
public final class Measures {

    private Measures() {}

    /** @return 该投影实际使用的聚合；度量字段不存在时返回 null */
    public static Agg aggOf(Projection.Measure m, ModelSpec model) {
        if (m.agg() != null) return m.agg();
        FieldSpec f = model.field(m.measure()).orElse(null);
        if (f == null) return null;
        return f.defaultAgg() != null ? f.defaultAgg() : Agg.SUM;
    }
}
