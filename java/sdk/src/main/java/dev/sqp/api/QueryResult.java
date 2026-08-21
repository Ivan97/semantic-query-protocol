package dev.sqp.api;

import java.util.List;
import java.util.Objects;

/**
 * 结果集。{@code schema}、{@code columns} 与请求的 {@code select}
 * 三处按下标对齐 —— 是同一个对应关系，不需要额外的关联逻辑。
 */
public record QueryResult(List<ColumnSchema> schema, List<Column> columns) {
    public QueryResult {
        schema  = List.copyOf(Objects.requireNonNull(schema, "QueryResult.schema"));
        columns = List.copyOf(Objects.requireNonNull(columns, "QueryResult.columns"));
    }

    public static QueryResult empty() { return new QueryResult(List.of(), List.of()); }
}
