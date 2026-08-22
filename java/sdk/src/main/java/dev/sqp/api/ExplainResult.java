package dev.sqp.api;

import dev.sqp.validate.Violation;

import java.util.List;

/**
 * 执行计划与成本预估，不执行查询。
 *
 * <p>这不是可选品：BI 前端需要在用户点「运行」<i>之前</i>就能说出
 * 「这个查询会扫 4.2 TB，预计 3 分钟」。没有它，前端要么盲目提交，
 * 要么自己重新实现一遍成本估算 —— 后者必然算错。
 *
 * <p><b>但「说不出」必须能被说出来。</b>两个预估值可空，{@code null} 表示
 * 这个实现给不出估算 —— 与 {@link QueryStats#bytesScanned} 同一条原则。
 *
 * <p>这里此前两个实现<b>各错各的</b>：Java 返回 {@code 0}（前端会显示
 * 「将扫描 0 字节」，看着像个便宜查询）；Python 返回写死的
 * {@code 4_200_000_000}（前端会显示「将扫描 4.2 GB」，一个<b>凭空编出来的
 * 具体数字</b>，而且比 0 更容易被当真）。同一个字段、两个实现、两种错法 ——
 * 与 {@code queryHash} 那一轮是同一个形状。
 *
 * @param estimatedBytesScanned 预估扫描字节数，{@code null} = 给不出估算
 * @param estimatedElapsedMs    预估耗时，{@code null} = 给不出估算
 * @param modelVersion 这份计划是<b>按哪一版模型</b>算的，可能为 null。
 *                     与 {@link QueryResponse#modelVersion()} 同一条：调用方拿
 *                     {@code (queryHash, modelVersion)} 做缓存键，那么
 *                     <b>explain 也得给得出这一对</b> —— 否则「先 explain 再决定
 *                     要不要跑」这条路上，前半段查不了缓存。
 */
public record ExplainResult(boolean valid, List<Violation> violations, String plan,
                            Long estimatedBytesScanned, Long estimatedElapsedMs,
                            String queryHash, String modelVersion) {
    public ExplainResult {
        violations = List.copyOf(violations == null ? List.of() : violations);
    }
}
