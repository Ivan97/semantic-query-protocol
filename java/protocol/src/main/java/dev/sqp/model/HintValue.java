package dev.sqp.model;

import java.util.Objects;

/**
 * 执行提示的值。
 *
 * <p>用密封层次而不是无类型的 {@code Object} 或 {@code String} ——
 * <b>无类型正是自由透传的形状</b>，而自由透传是这套机制要消灭的东西。
 */
public sealed interface HintValue {

    String typeName();

    record Int64(long v) implements HintValue {
        @Override public String typeName() { return "int"; }
    }

    record Bool(boolean v) implements HintValue {
        @Override public String typeName() { return "bool"; }
    }

    record Str(String v) implements HintValue {
        public Str { Objects.requireNonNull(v, "HintValue.Str.v"); }
        @Override public String typeName() { return "string"; }
    }
}
