package dev.sqp.api;

import dev.sqp.model.FieldKind;
import dev.sqp.model.ValueType;

/**
 * 结果列元信息。{@code unit} 与 {@code displayName} 随结果返回，
 * 前端渲染时不必再查一次元数据接口。
 */
public record ColumnSchema(String name, FieldKind kind, ValueType type,
                           String unit, String displayName) {}
