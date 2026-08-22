package dev.sqp.meta;

/**
 * 关系的基数。<b>推导出来的，模型里没有这个字段</b> ——
 * 见 {@link Relation#cardinality()}。
 *
 * <p>它决定聚合会不会被放大。实测（两个引擎逐值相同）：
 *
 * <table border="1">
 *   <caption>同一份数据，同一个 SUM(gmv)</caption>
 *   <tr><th></th><th>合计</th><th>行数</th></tr>
 *   <tr><td>不 join</td><td>7500.00</td><td>10</td></tr>
 *   <tr><td>{@link #TO_ONE}（dim_seller，left）</td><td>7500.00 ✓</td><td>10</td></tr>
 *   <tr><td>{@link #TO_MANY}（trade_tag，inner）</td><td><b>6500.00</b></td><td>7</td></tr>
 * </table>
 *
 * <p>而按 toMany 那一侧的维度分组之后，<b>每一行单看都完全正确</b>
 * （business 3000、coupon 1600、late 1900），错的只有「把它们加起来」——
 * 那正是前端最自然的动作（图表总计、小计行）。
 *
 * <p>所以结果不是<i>错的</i>，是<b>不可加的</b>（non-additive）。
 * 这个区分决定了扇出规则的形状，见 {@code docs/design/semantic-layer.md}。
 */
public enum Cardinality {
    /** 连接键覆盖了目标表的粒度 —— 每个事实行最多匹配一行，聚合不受影响。 */
    TO_ONE,
    /** 连接键没覆盖目标表的粒度 —— 一行可能匹配多行，聚合会被放大。 */
    TO_MANY
}
