package dev.sqp.model;

/**
 * 补齐的时间范围 —— 缺口要补到哪儿为止。
 *
 * <table border="1">
 *   <caption>请求 2026-01-01..2026-03-31，而数据只落在 1/5 到 2/2 之间</caption>
 *   <tr><th></th><th>补出来的日期范围</th></tr>
 *   <tr><td>{@link #QUERY_BOUNDS}</td><td>01-01 … 03-31，两头的空档也补</td></tr>
 *   <tr><td>{@link #DATA_BOUNDS}</td><td>01-05 … 02-02，只补中间的窟窿</td></tr>
 * </table>
 *
 * <p>差别不是美观问题：折线图用 {@code QUERY_BOUNDS} 会在两端拖出一段零，
 * 用 {@code DATA_BOUNDS} 则完全不显示那段时间 —— 「这段时间没有业务」与
 * 「这段时间没有数据」是两回事，只有发起查询的人知道自己问的是哪个。
 *
 * <h2>这个枚举是补上来的</h2>
 *
 * <p>它此前是 {@code Fill} 上的一个<b>自由字符串</b>，取值写在 proto 的注释里
 * （{@code // "queryBounds" | "dataBounds"}），而<b>没有任何一处执行它</b>：
 * 两个读取器都是「取到就用，取不到给默认值」，JSON Schema 也只写了
 * {@code type: string}。于是 {@code range: "totalNonsense"} 一路绿灯。
 *
 * <p>「未知枚举值不得静默丢弃」这条不变量此前只落到了六个<b>类型就是 enum</b>
 * 的字段上（{@code agg} / {@code scope} / {@code direction} / {@code nulls} /
 * {@code fill.mode} / {@code compare.output}）—— 唯独漏了这一个，
 * 因为它在类型上是字符串。<b>按名字找洞会漏掉伪装成字符串的那个。</b>
 */
public enum FillRange {

    /** 补到请求的时间范围两端。缺省即此。 */
    QUERY_BOUNDS("queryBounds"),

    /** 只补到实际有数据的首尾之间。 */
    DATA_BOUNDS("dataBounds");

    private final String wire;
    FillRange(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static FillRange fromWire(String s) {
        for (FillRange v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
