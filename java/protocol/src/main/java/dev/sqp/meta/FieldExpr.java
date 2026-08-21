package dev.sqp.meta;

import dev.sqp.model.Fn;
import dev.sqp.model.Literal;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 计算字段的取值表达式 —— 「这个字段是怎么算出来的」。
 *
 * <p>它属于方言四分法的<b>④ 物理绑定</b>：和表名、分区列一样是纯服务端配置，
 * <b>不出现在 GetModel 的响应里</b>。调用方看到的仍然是一个普通字段，
 * {@code allowedOps} 与类型标签照常生效，函数文本一个字都没进请求。
 *
 * <p>两种形态，互斥：
 * <ul>
 *   <li>{@link Call} —— 中性函数闭集（{@link Fn}）。可移植：同一份模型定义
 *       在多个引擎上都成立，翻译交给各方言</li>
 *   <li>{@link Native} —— 逐方言原生 SQL。<b>显式的逃生口</b>：有些东西确实
 *       没有跨引擎形式，硬造一个中性名是「抽象错了，将来所有引擎都得围着
 *       这个错误的名字适配」。用它把模型明确标成引擎绑定的，
 *       linter 据此拒绝把该模型装载到别的引擎上 —— 比假装可移植诚实</li>
 * </ul>
 *
 * <p><b>关于 Native 的诚实说法</b>：它是一段不透明 SQL，因此加载期能检查的
 * 只有「当前引擎有没有对应的绑定」。返回类型对不对、有没有引用不存在的列、
 * 里面写了什么，加载期<b>一概验不了</b>。这不是实现偷懒，是这种形态的固有代价，
 * 也正是它应当罕见的理由。它之所以还能接受，是因为原生 SQL 在<b>模型</b>里
 * ——被治理、被评审、被版本化——而不在请求里。
 */
public sealed interface FieldExpr {

    /** 中性函数调用。既可以是整个表达式，也可以作为另一个调用的实参（嵌套）。 */
    record Call(Fn fn, List<Arg> args) implements FieldExpr, Arg {
        public Call {
            Objects.requireNonNull(fn, "FieldExpr.Call.fn");
            args = List.copyOf(args == null ? List.of() : args);
        }
    }

    /**
     * 逐方言原生 SQL 片段，按引擎 family 索引。
     *
     * <p>片段里的列名是<b>物理列名</b>，写的人要自己对齐物理表。
     */
    record Native(Map<String, String> bindings) implements FieldExpr {
        public Native {
            bindings = Map.copyOf(bindings == null ? Map.of() : bindings);
        }
        public String forEngine(String family) { return bindings.get(family); }
    }

    /** 函数实参：字段引用、模型常量，或另一个调用。 */
    sealed interface Arg {}

    /**
     * 对模型中另一个字段的引用。
     *
     * <p>必须指向一个<b>非计算</b>字段 —— 计算字段引用计算字段就会有环，
     * 而「默认拒绝」这条规矩在这里的落法是：不允许，于是环不可能存在。
     * 嵌套用嵌套的 {@link Call} 表达，表达力没有损失。
     */
    record FieldRef(String field) implements Arg {
        public FieldRef {
            Objects.requireNonNull(field, "FieldExpr.FieldRef.field");
        }
    }

    /**
     * 模型里的常量（JSON 路径、分隔符、下标、兜底值）。
     *
     * <p>沿用协议的带类型字面量 {@code {"t":..,"v":..}}，不另造一套形状。
     */
    record Const(Literal value) implements Arg {
        public Const {
            Objects.requireNonNull(value, "FieldExpr.Const.value");
        }
    }
}
