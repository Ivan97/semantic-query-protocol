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

    /** 引擎画像未覆盖全部能力，未声明的默认视为不支持。 */
    public static final String MODEL_CAPABILITY_INCOMPLETE = "MODEL_CAPABILITY_INCOMPLETE";
}
