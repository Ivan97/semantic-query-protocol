package dev.sqp.meta;

/**
 * 资源上限。声明在被治理的对象（模型）上，比散落在每次请求里更难绕过，
 * 也更容易审计。0 表示不限制。
 *
 * <p>其中 maxOffset（最大分页深度）是同类框架普遍缺失、但运维上很要命的一项。
 */
public record Limits(long maxSize, long maxOffset, long timeoutMs, long maxBytesScanned) {
    public static final Limits NONE = new Limits(0, 0, 0, 0);
}
