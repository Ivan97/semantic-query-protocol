package dev.sqp.meta;

import dev.sqp.model.Agg;

/**
 * 预聚合表里的一列度量：{@code field} 的 {@code agg} 存在 {@code column} 里。
 *
 * <p>三段都要写全，一段都省不掉：
 *
 * <ul>
 *   <li><b>{@code field}</b> —— 模型里的字段名，不是列名。预聚合表也是这个模型的
 *       物理形态之一，说的该是同一套词</li>
 *   <li><b>{@code agg}</b> —— 存的是<b>哪一种</b>聚合。同一个字段可以有多列
 *       （{@code gmv_sum} 与 {@code gmv_max}），而它们能回答的问题完全不同。
 *       不写 agg 的话，一列 {@code gmv} 到底是和还是最大值，只能靠列名猜</li>
 *   <li><b>{@code column}</b> —— 物理列名。预聚合表的列几乎不可能和基表同名
 *       （基表叫 {@code gmv}，预聚合表得区分 {@code gmv_sum} / {@code gmv_max}），
 *       约定同名在这里是行不通的</li>
 * </ul>
 *
 * <p>{@code agg} 是<b>枚举而不是字符串</b>：能不能上卷由
 * {@link Agg#rollupOperator()} 推导，而推导要靠一个闭集。
 * 字符串的话，一个拼错的 {@code "avarage"} 会安静地变成「这一列没人用」。
 */
public record RollupMeasure(String field, Agg agg, String column) {}
