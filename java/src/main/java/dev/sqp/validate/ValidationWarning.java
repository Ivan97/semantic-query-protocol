package dev.sqp.validate;

import java.util.Objects;

/**
 * 校验期告警：不致命，但调用方必须知道。
 *
 * <p>它让「能用但有问题」这一大类状态有地方可说 —— 否则它们要么被静默吞掉，
 * 要么被迫升级成错误。能力模拟（{@code CAPABILITY_EMULATED}）是最典型的用例：
 * 查询能跑，但底下换了一种实现方式，调用方有权知道。
 */
public record ValidationWarning(String code, String target, String message) {
    public ValidationWarning {
        Objects.requireNonNull(code, "ValidationWarning.code");
        Objects.requireNonNull(target, "ValidationWarning.target");
    }

    @Override public String toString() { return code + " @ " + target; }
}
