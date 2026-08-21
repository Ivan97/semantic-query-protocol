package dev.sqp.sql;

import dev.sqp.model.Literal;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个已渲染的函数实参。
 *
 * <p>为什么同时给出 SQL 片段和原值：<b>多数方言只需要片段，少数需要原值</b>。
 * Postgres 的 {@code jsonb_extract_path_text} 要把路径拆成一串独立的 key
 * （{@code (col, 'vip', 'level')}），而 MySQL 与 MaxCompute 直接吃
 * {@code '$.vip.level'} 这个整串 —— 只给渲染好的字面量，Postgres 那侧就拆不出来了。
 *
 * @param sql      已渲染的 SQL 片段（列表达式或内联字面量）
 * @param constant 该实参若是模型常量则为其原值，否则为 {@code null}
 */
public record FnArg(String sql, Literal constant) {

    public boolean isConstant() { return constant != null; }

    /** 逗号拼接，绝大多数函数的实参列表都长这样。 */
    public static String joined(List<FnArg> args) {
        return joined(args, ", ");
    }

    /**
     * 按给定分隔符拼接。
     *
     * <p>Postgres 的 concat 要用 {@code ||} 操作符而不是同名函数（NULL 语义相反），
     * 所以分隔符不是常量。<b>必须在这里传分隔符，不能对拼好的串做字符串替换</b> ——
     * 实参里可能有内联的模型常量，{@code '北京, 上海'} 这种值会被替换掉里面的逗号。
     */
    public static String joined(List<FnArg> args, String separator) {
        List<String> parts = new ArrayList<>(args.size());
        for (FnArg a : args) parts.add(a.sql());
        return String.join(separator, parts);
    }

    /**
     * 该实参的字符串常量原值。
     *
     * <p>不是字符串常量就抛 —— 走到这里说明方言实现和 {@code Fn} 声明的
     * {@code ArgRule} 对不上，是编码错误，不是数据问题。模型侧的形状
     * 在装载期就由 lint 挡过了。
     */
    public String constString() {
        if (constant instanceof Literal.Str s) return s.v();
        throw new IllegalStateException(
                "expected a string constant here, got " + constant
                + " — dialect and Fn.ArgRule disagree");
    }
}
