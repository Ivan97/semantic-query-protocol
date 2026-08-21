package dev.sqp.api;

import dev.sqp.model.FieldKind;
import dev.sqp.model.ValueType;

/**
 * 结果列元信息。{@code unit} 与 {@code displayName} 随结果返回，
 * 前端渲染时不必再查一次元数据接口。
 *
 * <p><b>decimal 列必须自述精度。</b>协议不强制一个全局舍入模式 ——
 * 那会与各引擎的原生行为打架。取而代之的要求是结果自己说清楚，
 * 调用方据此决定怎么展示、要不要再舍入。声明而非规定，与能力三态同一个思路。
 * 见 {@code docs/semantics.md} §3.2。
 *
 * <p>为什么这件事非做不可：同一条 {@code AVG(gmv)} 查询，MySQL 送出
 * {@code "750.000000"}（6 位），Postgres 送出 {@code "750.0000000000000000"}
 * （16 位）。数学值相同、字符串不同，而协议规定 decimal 以字符串承载。
 * 不自述的话，调用方按字符串比对就会在换引擎时静默失配。
 *
 * @param scale        该列实际送出的小数位数；{@code null} 表示<b>说不清</b> ——
 *                     不是 decimal 列、整列为 NULL、或各行标度不一致。
 *                     用 {@code Integer} 而不是 {@code int} 是有意的：
 *                     「标度 0」与「不知道标度」是两件事，压成一个 0
 *                     会让调用方把未知当成整数。
 * @param roundingMode 该引擎在需要舍入时的模式（{@code "HALF_UP"} 等）。
 *                     这是<b>方言对自己引擎的声明</b>，不是 JDBC 报上来的 ——
 *                     JDBC 没有这个信息。{@code null} 表示该列无关舍入。
 */
public record ColumnSchema(String name, FieldKind kind, ValueType type,
                           String unit, String displayName,
                           Integer scale, String roundingMode) {

    /** 非 decimal 列，或还没测定标度时用的形态。 */
    public ColumnSchema(String name, FieldKind kind, ValueType type,
                        String unit, String displayName) {
        this(name, kind, type, unit, displayName, null, null);
    }

    /** 补上测定出来的精度自述。 */
    public ColumnSchema withPrecision(Integer scale, String roundingMode) {
        return new ColumnSchema(name, kind, type, unit, displayName, scale, roundingMode);
    }
}
