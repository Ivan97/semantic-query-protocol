package dev.sqp.meta;

/**
 * 同环比取不到对比期时怎么办。
 *
 * <h2>为什么开在模型上而不是请求上</h2>
 *
 * <p>与 {@link WeekStart} 同一条理由：<b>开在模型上的东西，是那些不能随请求变的东西</b>。
 * 而且这里还多一层 —— 放进请求参数的话，调用方永远可以自己选宽松，
 * 那这条保护就等于不存在。能放松的保护不是保护。
 *
 * <h2>严格拦的是什么</h2>
 *
 * <p>不是「某个分组的上期没数据」—— 那是真实答案，该给 NULL。
 * 严格拦的是<b>整个对比期一行都没有</b>：
 *
 * <pre>
 *   业务 2025 年才开张，问 2025 各月同比（P1Y）
 *   宽松  每一行的对比值都是 NULL，前端画出来是一片「0% 增长」
 *   严格  拒绝 —— 你问的是一个没有答案的问题
 * </pre>
 *
 * <p>这个区分是刻意的：逐行拒绝会让「二月份没生意」这种正常情况把整张报表打挂，
 * 而整期无数据说明<b>问题本身问错了</b>。
 *
 * <h2>默认是严格</h2>
 *
 * <p>与协议里所有其它默认同向。宽松的失败是静默的 ——
 * 一整列 NULL 被前端当成 0，画出来的图看着完全正常。
 */
public enum ComparePolicy {
    /** 整个对比期没有任何数据时，拒绝。默认。 */
    STRICT("strict"),
    /** 整个对比期没有任何数据时，对比值为 NULL，照常返回。 */
    LENIENT("lenient");

    private final String wire;

    ComparePolicy(String wire) { this.wire = wire; }

    public String wire() { return wire; }

    public static ComparePolicy fromWire(String s) {
        for (ComparePolicy p : values()) if (p.wire.equals(s)) return p;
        return null;
    }
}
