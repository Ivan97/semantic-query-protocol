package dev.sqp.api;

/**
 * 不致命但必须让人知道的事：指标已废弃、结果被截断、回退到了慢引擎、
 * 多事实表扇出可能导致重复计数、行级安全过滤已生效。
 *
 * <p>这个通道的价值在于，它让「能用但有问题」这一大类状态有地方可说 ——
 * 否则它们要么被静默吞掉，要么被迫升级成错误。
 */
public record Warning(String code, String message, String target) {}
