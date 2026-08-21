package dev.sqp.meta;

/**
 * 协议定义的引擎能力。
 *
 * <p>一项能力只有在同时满足两个条件时才存在：某个查询特性映射到它，
 * 且现实中有引擎缺少它。不满足就不该进这个枚举 —— 能力清单膨胀的代价
 * 是每个引擎画像都要多填一行。
 */
public enum Capability {
    /** {@code orderBy[i].nulls} —— NULLS FIRST/LAST */
    NULLS_ORDERING("nullsOrdering"),
    /** {@code TextMatch.ignoreCase} —— ILIKE 或等价物 */
    CASE_INSENSITIVE_MATCH("caseInsensitiveMatch"),
    /** {@code MeasureProjection.where} —— SUM(CASE WHEN ... END) */
    FILTERED_MEASURE("filteredMeasure"),
    /** {@code MeasureProjection.compare} —— 同环比 */
    COMPARE_PERIOD("comparePeriod"),
    /** {@code MeasureProjection.scope = all} —— 全量汇总，需窗口函数 */
    SCOPE_ALL("scopeAll"),
    /** {@code DimensionProjection.fill} —— 时间序列缺口补齐 */
    TIME_FILL("timeFill"),
    /** {@code Predicate.Or} */
    OR_PREDICATE("orPredicate"),
    /** {@code Predicate.Not} */
    NOT_PREDICATE("notPredicate"),
    /** {@code page.cursor} */
    CURSOR_PAGINATION("cursorPagination");

    private final String wire;
    Capability(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static Capability fromWire(String s) {
        for (Capability c : values()) if (c.wire.equals(s)) return c;
        return null;
    }
}
