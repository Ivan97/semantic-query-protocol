package dev.sqp.checkup;

/**
 * 体检发现的分类码。
 *
 * <p>与 {@code ErrorCode} 分开是刻意的：那些是<b>校验</b>的结论
 * （模型自己说得通吗），这些是<b>体检</b>的结论（模型说的跟数据一致吗）。
 * 混在一起会让「lint 通过」这句话的含义变得含糊 ——
 * 而 lint 通过恰恰不代表数据同意。
 */
public enum CheckupCode {
    /** 模型声明的 {@code grain} 在事实表里不唯一。 */
    GRAIN_NOT_UNIQUE(Severity.VIOLATION),
    /** 模型声明的 {@code grain} 列里有 NULL —— 那些行的身份是未定义的。 */
    GRAIN_HAS_NULL(Severity.WARNING),

    /** 关系声明的 {@code grain} 在目标表里不唯一 —— 「最多匹配一行」是假的。 */
    RELATION_GRAIN_NOT_UNIQUE(Severity.VIOLATION),
    /** 关系目标表的粒度列里有 NULL —— 那些行永远匹配不上，是死行。 */
    RELATION_GRAIN_HAS_NULL(Severity.WARNING),
    /**
     * 事实表里有行在目标表里找不到匹配，而关系是 {@code inner} —— <b>它们会被丢掉</b>。
     *
     * <p>与 {@link #RELATION_ORPHANS_NULLED} 分成两个码而不是一个码带个 kind 字段：
     * 分档由码自带，同一个码就没法一边是 WARNING 一边是 INFO。
     * 而这两件事的分量确实不同 —— 一个是少了行，一个只是多了几个 NULL。
     */
    RELATION_ORPHANS_DROPPED(Severity.WARNING),
    /** 同上，但关系是 {@code left} —— 行保留，来自目标表的字段是 NULL。 */
    RELATION_ORPHANS_NULLED(Severity.INFO),
    /** 没声明 {@code grain}，但连接列实测唯一 —— 声明出来可以拿到更好的基数。 */
    RELATION_GRAIN_UNDECLARED_BUT_UNIQUE(Severity.INFO),

    /** 这一条验不了，并且<b>明说</b>验不了 —— 默默跳过等于假装验过。 */
    NOT_CHECKABLE(Severity.WARNING);

    private final Severity severity;

    CheckupCode(Severity severity) { this.severity = severity; }

    /**
     * 分档由码<b>自带</b>，不由调用方传。
     *
     * <p>让调用方传等于允许同一个码在两处得到两种分档，
     * 而分档是「发布还是拒绝」的唯一依据。
     */
    public Severity severity() { return severity; }
}
