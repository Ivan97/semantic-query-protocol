package dev.sqp.model;

import java.util.Objects;

/**
 * 一个投影 = 一个输出列。
 *
 * <p>不拆 dimensions / measures 两个数组 —— 它们本质是同一件事。拆开就必然
 * 要再拿一个 Map 去挂每列的配置，然后靠字符串 key 弱关联，一致性无从保障，
 * 且同一指标无法用两种聚合出现两次。
 *
 * <p>顺序即列序，结果集按下标一一对应。
 */
public sealed interface Projection {

    /** 输出列别名。留空时由读取器取 field / measure 名填入。 */
    String as();

    record Dimension(String field, Granularity granularity, Fill fill, String as)
            implements Projection {
        public Dimension {
            Objects.requireNonNull(field, "Dimension.field");
            Objects.requireNonNull(as, "Dimension.as");
        }
    }

    /**
     * @param agg     留空则用模型声明的 defaultAgg
     * @param where   filtered measure，对应 SUM(CASE WHEN ... END)
     * @param scope   ALL 表示全量汇总，不受分页影响
     */
    record Measure(String measure, Agg agg, Predicate where,
                   Compare compare, Scope scope, String as) implements Projection {
        public Measure {
            Objects.requireNonNull(measure, "Measure.measure");
            Objects.requireNonNull(as, "Measure.as");
            if (scope == null) scope = Scope.PAGE;
        }
    }
}
