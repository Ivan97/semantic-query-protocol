package dev.sqp.api;

/**
 * 执行统计。
 *
 * <p>{@code rowCount} 是<b>本次返回行数</b>，不是总行数 —— 总行数在分析场景
 * 往往需要一次额外全扫，因此是 explain 的可选产出，绝不隐含在每次查询里。
 *
 * <p>计数一律 long。用 int 承载可能超界的计数，会在大表上以「构造容器时
 * 抛异常」这种莫名其妙的形式暴露出来。
 */
public record QueryStats(long rowCount, boolean truncated, TruncatedBy truncatedBy,
                         String nextCursor, long bytesScanned, long elapsedMs) {

    public static final QueryStats EMPTY = new QueryStats(0, false, null, null, 0, 0);
}
