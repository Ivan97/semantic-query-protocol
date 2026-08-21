package dev.sqp.model;

import java.util.Objects;

/**
 * 区间边界。
 *
 * <p>这里刻意只表达两种状态：有值、显式无界。
 * 「键根本没提供」不在本类型的表达范围内 —— 那是一个错误，
 * 由读取器报 {@code BETWEEN_BOUND_MISSING}，压根不会构造出 Between 节点。
 *
 * <p>对照：某些实现在边界为空时静默退化成 {@code >=} 或 {@code <=}，
 * 两侧都空时条件整个蒸发。那是静默的语义变更，正是「过滤没生效但结果看着正常」
 * 的经典形态。此处保留便利（显式 null 即无界），去掉静默。
 */
public sealed interface Bound {

    record Value(Literal literal) implements Bound {
        public Value { Objects.requireNonNull(literal, "Bound.Value.literal"); }
    }

    /** 显式声明这一侧无界。对应 JSON 中的 {@code "upper": null}。 */
    record Unbounded() implements Bound {}
}
