package dev.sqp.model;

import java.util.Objects;

/**
 * 类型化字面量。
 *
 * <p>值永远携带自己的类型，绝不裸传字符串。这一条单独就能消灭掉一大类线上事故：
 * {@code Str("0001")} 永远不会被推断成数字 1；{@code Decimal} 以字符串承载，
 * 避免 JSON number（IEEE double）在金额上丢精度。
 *
 * <p>密封层次即判别式：{@code Null} 是一个实实在在的 case，而不是「什么都没有」，
 * 于是「值是 null」与「字段没提供」在类型上就区分开了。
 */
public sealed interface Literal {

    ValueType type();

    record Str(String v) implements Literal {
        public Str { Objects.requireNonNull(v, "Str.v"); }
        @Override public ValueType type() { return ValueType.STRING; }
    }

    record Int64(long v) implements Literal {
        @Override public ValueType type() { return ValueType.INT; }
    }

    /** 十进制。以字符串承载 —— JSON number 是 double，金额过一遍必丢精度。 */
    record Decimal(String v) implements Literal {
        public Decimal { Objects.requireNonNull(v, "Decimal.v"); }
        @Override public ValueType type() { return ValueType.DECIMAL; }
    }

    record Bool(boolean v) implements Literal {
        @Override public ValueType type() { return ValueType.BOOL; }
    }

    /** ISO-8601 日期，无时区。日期就是日期，不带时分秒。 */
    record Date(String v) implements Literal {
        public Date { Objects.requireNonNull(v, "Date.v"); }
        @Override public ValueType type() { return ValueType.DATE; }
    }

    /** ISO-8601 时刻，必须带时区偏移。 */
    record Timestamp(String v) implements Literal {
        public Timestamp { Objects.requireNonNull(v, "Timestamp.v"); }
        @Override public ValueType type() { return ValueType.TIMESTAMP; }
    }

    record Null() implements Literal {
        @Override public ValueType type() { return ValueType.NULL; }
    }

    /**
     * 相对时间。{@code tz} 必填 —— 跨时区的「昨天」是不同的一天，
     * 让调用方显式声明比服务端按机器时区猜要安全。
     *
     * <p>此处允许 {@code tz} 为 null 进入对象，是为了让校验器能报出
     * {@code RELATIVE_TZ_REQUIRED} 并指向精确位置；若在构造期直接抛异常，
     * 就只能给出一个没有 JSON Pointer 的堆栈。
     */
    record Relative(String expr, String anchor, String tz) implements Literal {
        @Override public ValueType type() { return ValueType.RELATIVE; }
    }
}
