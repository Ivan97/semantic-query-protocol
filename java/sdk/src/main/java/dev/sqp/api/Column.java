package dev.sqp.api;

import java.util.List;
import java.util.Objects;

/**
 * 一列数据。
 *
 * <p>列式而非对象数组：宽结果集下体积小 3–10 倍，且与列存引擎的产出形态一致。
 * 最该避免的是每个单元格自带列名的行式结构 —— 列名按「行数 × 列数」重复传输。
 *
 * <p>值统一以字符串承载，类型由 {@link ColumnSchema} 给出，与 decimal 用字符串
 * 编码同理：避免在传输层引入 double 精度问题。
 */
public record Column(List<String> values, List<Boolean> nulls) {
    public Column {
        values = List.copyOf(Objects.requireNonNull(values, "Column.values"));
        nulls  = List.copyOf(nulls == null ? List.of() : nulls);
    }

    public int size() { return values.size(); }
}
