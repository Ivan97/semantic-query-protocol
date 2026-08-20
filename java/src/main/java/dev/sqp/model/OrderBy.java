package dev.sqp.model;

import java.util.Objects;

/**
 * 排序项。
 *
 * @param ref 引用 select 中的别名，而不是重写字段名 ——
 *            想按未投影的列排序，就先把它投影出来。
 */
public record OrderBy(String ref, SortDirection direction, NullOrder nulls) {
    public OrderBy {
        Objects.requireNonNull(ref, "OrderBy.ref");
        if (direction == null) direction = SortDirection.ASC;
    }
}
