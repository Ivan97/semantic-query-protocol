package dev.sqp.meta;

import java.util.Objects;

/**
 * 一对连接列。
 *
 * <p>用「对」而不是 {@code local[] / foreign[]} 两个平行数组：后者可以长度不等，
 * 而那是一个<b>不该表示得出来的状态</b>。多列 join 时配对关系也一眼可见。
 *
 * @param local   <b>本模型的字段名</b>。走与查询路径同一份列解析 ——
 *                所以它可以是计算字段，也可以是映射到物理分区列的语义字段
 * @param foreign <b>目标表的列名</b>。目标表不是一个模型，它没有字段
 */
public record JoinColumn(String local, String foreign) {
    public JoinColumn {
        Objects.requireNonNull(local, "JoinColumn.local");
        Objects.requireNonNull(foreign, "JoinColumn.foreign");
    }
}
