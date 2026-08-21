package dev.sqp.model;

import java.util.Objects;

/**
 * 时间序列缺口补齐。交给前端自己补，月粒度和闰日上出错是迟早的事。
 *
 * <p>{@code range} 曾经是自由字符串，取值只写在 proto 的注释里而无人执行 ——
 * 见 {@link FillRange} 的类注释。
 */
public record Fill(FillMode mode, FillRange range) {
    public Fill { Objects.requireNonNull(mode, "Fill.mode"); }
}
