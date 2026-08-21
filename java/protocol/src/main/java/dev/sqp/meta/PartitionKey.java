package dev.sqp.meta;

import java.util.Objects;

/**
 * 分区键：语义层字段到物理分区列的映射。
 *
 * <p>语义层与物理层的类型可以不同 —— MaxCompute 的 {@code ds} 通常是
 * {@code yyyymmdd} 字符串，但语义层仍应声明 {@code order_time: date}，
 * 调用方永远传标准日期，格式转换在 Dialect 里做。
 * <b>物理细节泄漏进语义层，等于把方言差异推给了每个调用方。</b>
 *
 * @param required 为 true 时，查询必须带上能裁剪该分区的谓词
 */
public record PartitionKey(String field, String column, String format, boolean required) {
    public PartitionKey { Objects.requireNonNull(field, "PartitionKey.field"); }
}
