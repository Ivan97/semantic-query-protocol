package dev.sqp.model;

public enum Agg {
    SUM("sum"), AVG("avg"), MIN("min"), MAX("max"),
    COUNT("count"), COUNT_DISTINCT("countDistinct");

    private final String wire;

    Agg(String wire) {
        this.wire = wire;
    }

    public String wire() { return wire; }

    /**
     * 把<b>已经聚合过一次</b>的值再聚一次，用哪个算子。{@code null} 表示<b>聚不了</b>。
     *
     * <p>这是预聚合选表的全部安全性所在，而且它是<b>推导出来的、不是声明的</b> ——
     * 「这个聚合能不能上卷」是聚合本身的性质，不是某张表的性质。
     * 让模型作者逐表声明，就等于给了他一个写错就静默算错的地方。
     *
     * <table border="1">
     *   <caption>实测（{@code hotel_trade} 10 行 → 按 (city, order_time) 预聚合 8 组）</caption>
     *   <tr><th>聚合</th><th>上卷</th><th>明细的答案</th><th>不这么做会得到</th></tr>
     *   <tr><td>{@code sum}</td><td>{@code SUM}</td><td>7500</td><td>—</td></tr>
     *   <tr><td>{@code max}</td><td>{@code MAX}</td><td>1200</td><td>—</td></tr>
     *   <tr><td>{@code count}</td><td><b>{@code SUM}</b></td><td>10</td>
     *       <td>再 {@code COUNT} 一次得到 8 —— 数的是组数不是行数</td></tr>
     *   <tr><td>{@code avg}</td><td><b>不能</b></td><td>北京 750</td>
     *       <td>对平均再平均得到 <b>666.67</b></td></tr>
     *   <tr><td>{@code countDistinct}</td><td><b>不能</b></td><td>3</td>
     *       <td>把各组的去重数加起来得到 <b>9</b></td></tr>
     * </table>
     *
     * <p>{@code count} 那一行值得单看：它<b>能</b>上卷，但<b>不是用它自己</b>。
     * 「上卷算子等于原算子」这个想当然的写法，会在这一个值上静默数错。
     *
     * <p>{@code avg} 在<b>请求粒度恰好等于预聚合粒度</b>时其实可以直接用
     * （那时根本没有上卷发生）。刻意<b>不做</b>这个特例：它的收益远小于
     * 它带来的那个分支，而分支正是这类逻辑出错的地方。
     */
    public Agg rollupAgg() {
        return switch (this) {
            case SUM, COUNT -> SUM;   // COUNT 的上卷【不是 COUNT】，见上表
            case MIN -> MIN;
            case MAX -> MAX;
            case AVG, COUNT_DISTINCT -> null;
        };
    }

    /** 能不能从「已经聚合过一次的值」再算出来。 */
    public boolean rollsUp() { return rollupAgg() != null; }

    /**
     * 这个聚合输出的是<b>行数</b>，不是被聚合字段的那种量。
     *
     * <p>于是 {@code count(gmv)} 那一列的语义类型是 {@code int}，
     * 而且<b>没有单位</b> —— 沿用字段的 {@code decimal} / {@code CNY} 的话，
     * 前端会把「10 单」渲染成 <b>10.00 CNY</b>。
     *
     * <p>与「时间分量抽取出来的是整数」是同一个形状：
     * <b>有些投影的输出类型不是那个字段声明的类型</b>。
     */
    public boolean countsRows() { return this == COUNT || this == COUNT_DISTINCT; }

    public static Agg fromWire(String s) {
        for (Agg v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
