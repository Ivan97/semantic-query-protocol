package dev.sqp.model;

/**
 * 执行段。永不改变结果集内容。
 *
 * <p>只能收窄，不能放宽：有效值 = min(request, model.limits, tenant.policy)。
 * 0 表示未指定。
 */
public record QueryOptions(long waitMs, long timeoutMs, long maxBytesScanned) {
    public static final QueryOptions UNSET = new QueryOptions(0L, 0L, 0L);
}
