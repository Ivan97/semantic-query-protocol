package dev.sqp.model;

import java.util.List;
import java.util.Objects;

/**
 * 谓词树。封闭的判别式联合。
 *
 * <p>不存在「既像分支又像叶子」的中间态：一个节点要么是逻辑组合子，
 * 要么是带字段的叶子，由类型本身决定，而不是靠若干互斥字段的赋值组合。
 *
 * <p><b>协议中没有恒真 / 恒假谓词。</b>那是一个过滤器绕过原语 ——
 * 一旦它可以从请求参数触达，任意字段的过滤条件都能被外部置为无效。
 * 要「不过滤」，就不要传这个条件。
 */
public sealed interface Predicate {

    /** 带字段与运算符名的叶子节点。运算符白名单校验只作用于这一层。 */
    sealed interface Leaf extends Predicate {
        String field();
        /** 与 {@code FieldSpec.allowedOps} 中的取值一致的运算符名。 */
        String opName();
    }

    /** n 元合取。operands 为空表示恒真 —— 有定义，客户端拼接条件时不必特判空集合。 */
    record And(List<Predicate> operands) implements Predicate {
        public And { operands = List.copyOf(Objects.requireNonNull(operands, "And.operands")); }
    }

    /** n 元析取。operands 为空表示恒假。 */
    record Or(List<Predicate> operands) implements Predicate {
        public Or { operands = List.copyOf(Objects.requireNonNull(operands, "Or.operands")); }
    }

    record Not(Predicate operand) implements Predicate {
        public Not { Objects.requireNonNull(operand, "Not.operand"); }
    }

    record Comparison(String field, CompareOp op, Literal value) implements Leaf {
        public Comparison {
            Objects.requireNonNull(field, "Comparison.field");
            Objects.requireNonNull(op, "Comparison.op");
            Objects.requireNonNull(value, "Comparison.value");
        }
        @Override public String opName() { return op.wire(); }
    }

    record InList(String field, boolean negated, List<Literal> values) implements Leaf {
        public InList {
            Objects.requireNonNull(field, "InList.field");
            values = List.copyOf(Objects.requireNonNull(values, "InList.values"));
        }
        @Override public String opName() { return negated ? "notIn" : "in"; }
    }

    record Between(String field, Bound lower, Bound upper,
                   boolean lowerInclusive, boolean upperInclusive) implements Leaf {
        public Between {
            Objects.requireNonNull(field, "Between.field");
            Objects.requireNonNull(lower, "Between.lower");
            Objects.requireNonNull(upper, "Between.upper");
        }
        @Override public String opName() { return "between"; }
    }

    record NullCheck(String field, boolean negated) implements Leaf {
        public NullCheck { Objects.requireNonNull(field, "NullCheck.field"); }
        @Override public String opName() { return negated ? "isNotNull" : "isNull"; }
    }

    record TextMatch(String field, TextOp op, String pattern,
                     String escape, boolean ignoreCase) implements Leaf {
        public TextMatch {
            Objects.requireNonNull(field, "TextMatch.field");
            Objects.requireNonNull(op, "TextMatch.op");
            Objects.requireNonNull(pattern, "TextMatch.pattern");
        }
        @Override public String opName() { return op.wire(); }
    }

    /**
     * 扩展运算符。名字必须落在 {@code x:} 命名空间下，并且必须在模型的
     * operators 中声明元数与值类型，否则校验器与前端都无法处理它。
     *
     * <p>这样既保留了开放扩展性，又保留了「校验器此刻能判定请求是否合法」——
     * 这才是封闭性真正有价值的部分，而不是「列表永远不变」。
     */
    record Extension(String field, String op, List<Literal> args) implements Leaf {
        public Extension {
            Objects.requireNonNull(field, "Extension.field");
            Objects.requireNonNull(op, "Extension.op");
            args = List.copyOf(Objects.requireNonNull(args, "Extension.args"));
        }
        @Override public String opName() { return op; }
    }
}
