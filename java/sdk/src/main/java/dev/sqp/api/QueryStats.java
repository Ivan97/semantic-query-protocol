package dev.sqp.api;

/**
 * 执行统计。
 *
 * <p>{@code rowCount} 是<b>本次返回行数</b>，不是总行数 —— 总行数在分析场景
 * 往往需要一次额外全扫，因此是 explain 的可选产出，绝不隐含在每次查询里。
 *
 * <p>计数一律 long。用 int 承载可能超界的计数，会在大表上以「构造容器时
 * 抛异常」这种莫名其妙的形式暴露出来。
 *
 * @param bytesScanned 扫描字节数，<b>{@code null} 表示不知道</b>，不是 0。
 *                     见下面那一节 —— 这个区分不是洁癖。
 * @param elapsedMs    实测耗时。这个是真的量出来的，所以是 {@code long}
 *                     而不是 {@code Long} —— 执行器总归知道自己跑了多久。
 */
public record QueryStats(long rowCount, boolean truncated, TruncatedBy truncatedBy,
                         String nextCursor, Long bytesScanned, long elapsedMs) {

    /**
     * <h2>为什么 {@code bytesScanned} 必须可空</h2>
     *
     * <p>这个字段此前是 {@code long}，而且<b>恒为 0</b> —— 没有任何执行器
     * 真的去量过。于是「这次查询扫了 0 字节」与「我不知道扫了多少」
     * 在结构上就是同一个值。
     *
     * <p>后果不是「少一个指标」，是<b>一整条治理链默默失效</b>：
     *
     * <ol>
     *   <li>调用方给了 {@code options.maxBytesScanned}，模型给了
     *       {@code limits.maxBytesScanned} —— 两者都只在<b>校验期</b>被比较
     *       （请求预算不得超过模型天花板）。真正的<b>事后</b>闸门
     *       「扫超了就停」需要读这个字段，而它永远是 0，
     *       所以任何这样的闸门都会<b>一律放行</b>。</li>
     *   <li>于是 {@link TruncatedBy#BYTE_BUDGET} 这个枚举值
     *       <b>一处都产生不出来</b>：说不出扫了多少，就没法说「因为扫超了才停」。</li>
     * </ol>
     *
     * <p>协议在别处的态度一贯是三态而不是二态（能力的
     * native / emulated / unsupported、decimal 标度的「说不清」是 null 而不是 0）。
     * 这里也该是。<b>说不知道，好过报一个会被当真的 0。</b>
     *
     * <h2>不变量：说不出字节数，就不能说是字节预算截的</h2>
     *
     * <p>{@code truncatedBy = BYTE_BUDGET} 而 {@code bytesScanned = null}
     * 是自相矛盾的 —— 直接拒绝构造。非法状态不可表示。
     */
    public QueryStats {
        if (truncatedBy == TruncatedBy.BYTE_BUDGET && bytesScanned == null) {
            throw new IllegalArgumentException(
                    "truncatedBy=BYTE_BUDGET 却说不出 bytesScanned —— "
                    + "「因为扫超了才停」这句话要成立，先得知道扫了多少");
        }
    }

    /** 无统计可言：校验就没通过、或者还在跑。字节数<b>不知道</b>，不是 0。 */
    public static final QueryStats EMPTY = new QueryStats(0, false, null, null, null, 0);

    /** 引擎报不出字节数时用这个 —— 比手写一个 {@code null} 更难被误读成 0。 */
    public static QueryStats withoutByteCount(long rowCount, boolean truncated,
                                              TruncatedBy truncatedBy, String nextCursor,
                                              long elapsedMs) {
        return new QueryStats(rowCount, truncated, truncatedBy, nextCursor, null, elapsedMs);
    }
}
