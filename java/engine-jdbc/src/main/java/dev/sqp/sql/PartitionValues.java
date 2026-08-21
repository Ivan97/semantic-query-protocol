package dev.sqp.sql;

import dev.sqp.meta.PartitionKey;
import dev.sqp.meta.WeekStart;
import dev.sqp.model.Literal;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 分区值格式化。<b>所有方言共用这一份</b>。
 *
 * <p>抽出来的理由：这段逻辑不是引擎差异，是 {@link PartitionKey#format()} 声明的
 * 直接后果 —— 谁来执行都该得到同一个结果。两个方言各写一份的代价已经付过了：
 * MaxCompute 按 format 转，MySQL 直接返回原始日期串，而 SQL 文本里那个位置
 * 只是一个 {@code ?}，字符串断言永远看不见这个差异。
 *
 * <p>不转格式的后果不是报错，是<b>查不到行</b>：
 * {@code ds = '2026-01-05'} 打在存着 {@code '20260105'} 的列上，
 * 谓词合法、SQL 合法、执行成功、返回空集。带聚合时更隐蔽 ——
 * 返回的是一行 NULL，不是零行。没有人会来报障。
 */
final class PartitionValues {

    private PartitionValues() {}

    /**
     * @param weekStart 仅用于相对时间求值。分区值本身与周起始无关，
     *                  但 {@code -P1W} 这类相对量要先落成具体日期才能格式化
     */
    static Object format(PartitionKey key, Literal value, WeekStart weekStart) {
        String fmt = key == null ? null : key.format();
        if (fmt == null || fmt.isBlank()) return raw(value);

        DateTimeFormatter f = DateTimeFormatter.ofPattern(fmt);
        return switch (value) {
            case Literal.Date d -> LocalDate.parse(d.v()).format(f);
            case Literal.Relative r -> RelativeTimeEvaluator.toDate(r, weekStart).format(f);
            // 其余类型不做格式化：分区列声明成 string 时，值本来就该原样下推
            default -> raw(value);
        };
    }

    /**
     * 未声明格式时的原样取值。
     *
     * <p><b>穷尽 switch，没有 default 分支</b>。这一点是刻意的：
     * 曾经写成 {@code default -> String.valueOf(l)}，于是 Relative 字面量被
     * 绑成了 {@code "Relative[expr=-P1D, anchor=today, tz=Asia/Shanghai]"} ——
     * 记录类的 toString 当成分区值打进 WHERE。谓词合法、SQL 合法、执行成功、
     * 返回空集。正是这个类的 javadoc 说自己要消灭的那种失败。
     *
     * <p>更要紧的是形状：sealed interface 让编译器守着穷尽性，
     * 加一个新的字面量类型会让这里<b>编译失败</b>；有 default 分支时它只会
     * 静默产出垃圾。宁可编译不过，不要运行时悄悄错。
     */
    static Object raw(Literal l) {
        return switch (l) {
            case Literal.Str s -> s.v();
            case Literal.Int64 i -> i.v();
            case Literal.Date d -> d.v();
            case Literal.Bool b -> b.v();
            case Literal.Decimal d -> new java.math.BigDecimal(d.v());
            // 未声明 format 却传了这两种：分区列存的是什么形态无从得知，
            // 猜一个下推就是在赌。宁可响亮地拒绝
            case Literal.Timestamp t -> throw new IllegalArgumentException(
                    "分区键未声明 format，无法把 timestamp 落成分区值: " + t.v()
                    + "。请在模型的 partitionKeys 上声明 format");
            case Literal.Relative r -> throw new IllegalArgumentException(
                    "分区键未声明 format，无法把相对时间落成分区值: " + r.expr()
                    + "。请在模型的 partitionKeys 上声明 format");
            case Literal.Null n -> throw new IllegalArgumentException(
                    "分区键不接受 null 值 —— 那等于不裁剪");
        };
    }
}
