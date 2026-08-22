package dev.sqp.meta;

import dev.sqp.model.Agg;

import java.util.List;
import java.util.Objects;

/**
 * 一张预聚合表。
 *
 * <p><b>不是「第二个物理绑定」，是明细表的一个可选加速。</b> 两者不对等：
 * 明细表<b>永远</b>答得了任何查询，预聚合表只在它答得对的时候才被选中。
 * 把它们并列成 {@code bindings[]} 会把这个不对称藏起来。
 *
 * <pre>{@code
 * "physical": {
 *   "table": "hotel_trade",
 *   "rollups": [{
 *     "table": "hotel_trade_city_1d",
 *     "grain": ["city", "order_time"],
 *     "measures": [
 *       { "field": "gmv", "agg": "sum", "column": "gmv_sum" },
 *       { "field": "gmv", "agg": "max", "column": "gmv_max" }
 *     ]
 *   }]
 * }
 * }</pre>
 *
 * <h2>验不了的那一条，写清楚</h2>
 *
 * <p><b>{@code grain} 里的时间字段必须按基表的粒度存。</b> 也就是说
 * {@code order_time} 在预聚合表里是原值，不是被截断过的。
 *
 * <p>这一条<b>lint 检查不了</b> —— 预聚合表不是一个模型，这里没有它的列清单，
 * 更看不出那一列被截断过。与 {@link Relation} 的 {@code foreign} 验不了同源：
 * <b>能验的都验，验不了的写清楚</b>。
 *
 * <p>违反它的后果是具体的：预聚合表按月存，而查询要按天分组 ——
 * 生成的 SQL 完全合法，每个月的数字被贴到该月第一天上。
 *
 * @param table    预聚合表名
 * @param grain    这张表按哪些<b>字段名</b>分组。用字段名不是列名 ——
 *                 与模型级 {@code grain} 同一条：它是建模声明不是存储细节
 * @param measures 这张表存了哪些度量、各自预先聚合成了什么
 */
public record Rollup(String table, List<String> grain, List<RollupMeasure> measures) {

    public Rollup {
        grain    = List.copyOf(grain    == null ? List.of() : grain);
        measures = List.copyOf(measures == null ? List.of() : measures);
    }

    /**
     * 这张表能不能提供 {@code field} 的 {@code agg}，能的话在哪一列。
     *
     * @return 物理列名；这张表没存就返回 null
     */
    public String columnFor(String field, Agg agg) {
        for (RollupMeasure m : measures) {
            if (Objects.equals(m.field(), field) && m.agg() == agg) return m.column();
        }
        return null;
    }

    /** 粗细的比较用列数：列少的更粗、行更少。见 {@link Rollups#select} 里为什么用它。 */
    public int width() { return grain.size(); }
}
