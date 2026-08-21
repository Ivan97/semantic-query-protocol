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
 * <p>三种形态，互斥：
 * <ul>
 *   <li>{@link Column} —— 直接指向一个<b>物理列</b>。最朴素的一种，
 *       用来给同一列换一个语义身份</li>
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

    /**
     * 直接指向一个物理列。
     *
     * <p>存在的理由是一个真实的表达力缺口：{@code gmv} 声明为度量，于是
     * {@code gmv >= 500} 永远意味着 {@code HAVING SUM(gmv) >= 500} ——
     * <b>协议说不出「只统计单笔 ≥ 500 的订单」</b>。
     *
     * <p>补法不是给谓词加一个「按行还是按组」的查询期开关。那会让同一个字段
     * 有两种含义，而 {@code allowedOps} 只能对着字段名说话 ——
     * 你没法「允许按组过滤但禁止按单笔过滤」。更要紧的是 UI：一个字段配一个
     * 用户多半会看错的开关，远不如两个名字清楚的字段。
     *
     * <p>正确的补法是让<b>模型</b>把同一列再暴露一次，换一个语义身份：
     * {@code gmv} 是度量（可聚合），{@code order_amount} 是维度
     * （行级、可过滤、不可分组）。两者各有各的 {@code allowedOps}，
     * 各有各的显示名，落 WHERE 还是 HAVING 仍然由字段性质推导 ——
     * 那条规矩一个字都不用改。
     *
     * <p>用逐方言绑定其实也能做到（{@code {"bindings":{"mysql":"gmv",...}}}），
     * 但那样要为每个引擎重复一遍，还会让模型被 linter 判定为引擎绑定的。
     * 列名是<b>引擎中立</b>的，值得有个一等形态。
     */
    record Column(String column) implements FieldExpr {
        public Column {
            Objects.requireNonNull(column, "FieldExpr.Column.column");
        }
    }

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
