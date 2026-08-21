package dev.sqp.model;

/**
 * 分页。游标而非 offset —— 深分页 offset 在列存上是性能悬崖。
 *
 * <p>{@code limit} 为 0 表示未指定：不限制，仅受模型与租户策略的上限约束。
 * 绝不设「默认 10000」这类静默截断 —— 那是最坏的一种默认值：
 * 数据少了，而没有任何人知道。
 */
public record Page(long limit, String cursor) {
    public static final Page UNSET = new Page(0L, null);
}
