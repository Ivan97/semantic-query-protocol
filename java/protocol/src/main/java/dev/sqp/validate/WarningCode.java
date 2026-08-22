package dev.sqp.validate;

/** 稳定告警码。与 {@link ErrorCode} 同样只增不改。 */
public final class WarningCode {
    private WarningCode() {}

    /** 引擎不原生支持该能力，但能等价模拟。查询会跑，实现方式与预期不同。 */
    public static final String CAPABILITY_EMULATED = "CAPABILITY_EMULATED";

    /** 结果被截断。任何截断都必须显式说出来。 */
    public static final String RESULT_TRUNCATED = "RESULT_TRUNCATED";

    /** 行级安全过滤已生效。 */
    public static final String ROW_FILTER_APPLIED = "ROW_FILTER_APPLIED";

    /** 指标已废弃。 */
    public static final String MEASURE_DEPRECATED = "MEASURE_DEPRECATED";

    /** 多事实表关联可能导致扇出重复计数。 */
    public static final String FANOUT_RISK = "FANOUT_RISK";

    /**
     * 关系没有声明目标表的 {@code grain}，因此基数只能<b>保守地按一对多处理</b>。
     *
     * <p>说不出「目标表一行代表什么」，就没有依据断言「最多匹配一行」——
     * 默认拒绝那一侧。代价是它会被当成会放大聚合的关系。
     *
     * <p>这一条<b>不是恒响的</b>：只在模型真的声明了关系、且那条关系缺 grain 时才发。
     */
    public static final String MODEL_RELATION_GRAIN_UNDECLARED = "MODEL_RELATION_GRAIN_UNDECLARED";

    /** 引擎画像未覆盖全部能力，未声明的默认视为不支持。 */
    public static final String MODEL_CAPABILITY_INCOMPLETE = "MODEL_CAPABILITY_INCOMPLETE";
}
