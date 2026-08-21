package dev.sqp.api;

import dev.sqp.validate.Violation;

import java.util.List;

/**
 * 执行计划与成本预估，不执行查询。
 *
 * <p>这不是可选品：BI 前端需要在用户点「运行」<i>之前</i>就能说出
 * 「这个查询会扫 4.2 TB，预计 3 分钟」。没有它，前端要么盲目提交，
 * 要么自己重新实现一遍成本估算 —— 后者必然算错。
 */
public record ExplainResult(boolean valid, List<Violation> violations, String plan,
                            long estimatedBytesScanned, long estimatedElapsedMs, String queryHash) {
    public ExplainResult {
        violations = List.copyOf(violations == null ? List.of() : violations);
    }
}
