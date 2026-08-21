package dev.sqp.model;

import java.util.Objects;

/** 时间序列缺口补齐。交给前端自己补，月粒度和闰日上出错是迟早的事。 */
public record Fill(FillMode mode, String range) {
    public Fill { Objects.requireNonNull(mode, "Fill.mode"); }
}
