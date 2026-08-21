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

    /**
     * @param granularity 时间<b>截断</b>：{@code month} 给 {@code 2026-01-01}，保留年份
     * @param datePart    时间<b>抽取</b>：{@code monthOfYear} 给 {@code 1}，丢掉年份
     *
     * <p>后两者互斥。这里不抛异常 —— 两个都写是调用方的错，而协议的约定是
     * <b>把问题作为 violation 一次报全</b>，不是在绑定层炸掉。校验器报
     * {@code DATE_PART_WITH_GRANULARITY}。
     */
    record Dimension(String field, Granularity granularity, DatePart datePart,
                     Fill fill, String as) implements Projection {
        public Dimension {
            Objects.requireNonNull(field, "Dimension.field");
            Objects.requireNonNull(as, "Dimension.as");
        }

        /** 分桶表达式的两种形态之一是否存在 —— 判「投影的是不是裸列」用它。 */
        public boolean isBucketed() { return granularity != null || datePart != null; }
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
