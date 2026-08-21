package dev.sqp.model;

/**
 * 时间分量抽取 —— 从时间值里取出一个<b>周期性的整数</b>，丢掉它所在的周期。
 *
 * <p>与 {@link Granularity} 是两件事，不是一件事的两种写法：
 *
 * <table border="1">
 *   <caption>2026-01-04 09:30 上的差别</caption>
 *   <tr><th></th><th>结果</th><th>类型</th><th>跨年</th></tr>
 *   <tr><td>{@code granularity = month}</td><td>{@code 2026-01-01}</td>
 *       <td>date</td><td>2025 年一月与 2026 年一月是<b>两个</b>桶</td></tr>
 *   <tr><td>{@code datePart = monthOfYear}</td><td>{@code 1}</td>
 *       <td>int</td><td>两年的一月并成<b>同一个</b>桶</td></tr>
 * </table>
 *
 * <p>「哪个月最旺」「周几的量最高」问的是后者。截断保留年份，因此表达不了它。
 * 两者互斥：先截断再抽取要么冗余要么丢信息，写在一起是调用方搞混了，
 * 应当报错而不是替他挑一个。
 *
 * <h2>为什么它该进协议，而绝大多数函数不该</h2>
 *
 * 按 {@code docs/dialect.md} 的四分法，函数按<b>参数由谁决定</b>归类。
 * 时间分量是<b>调用方每次查询决定</b>的（同一张报表这次看月份、下次看周几），
 * 且跨引擎有共同语义 —— 与 {@link Granularity} 完全同构。
 * 而 JSON 路径、拼接规则那些是<b>模型决定</b>的，归计算字段。
 *
 * <h2>{@link #DAY_OF_WEEK} 的编号是钉死的，不是随引擎</h2>
 *
 * <b>ISO-8601：1 = 周一 … 7 = 周日。</b>不钉死的话，同一个周日在
 * MySQL {@code DAYOFWEEK()} 是 1、{@code WEEKDAY()} 是 6，
 * Postgres {@code EXTRACT(DOW)} 是 0、{@code EXTRACT(ISODOW)} 是 7 ——
 * 四套基准，两两不同。最朴素的翻译（各取各家的「那个」函数）会让同一条查询
 * 在两个引擎上返回不同的数字，<b>而两边都执行成功、都返回整数</b>。
 * 这正是本协议反复防的那类失败：错得无声无息。
 *
 * <p>所以方言里的移位（MySQL/MaxCompute 的 {@code WEEKDAY(x) + 1}）不是凑数，
 * 是把引擎的内部基准翻译成协议承诺的那一个。
 *
 * <h2>{@code weekOfYear} 是被刻意挡在外面的</h2>
 *
 * 它的入场券其实过了前两条：MySQL {@code WEEKOFYEAR()} 与
 * Postgres {@code EXTRACT(WEEK)} 都是 ISO 周序，实测逐值相同。挡它的是另外两条：
 *
 * <ol>
 *   <li><b>它和本协议已有的 {@code weekStart} 打架。</b>{@link dev.sqp.meta.WeekStart}
 *       是模型级声明，可以是周日起算；而 ISO 周序按定义<b>恒以周一为界</b>。
 *       收进来等于让同一个模型里存在两个「周」的定义，
 *       且 {@code granularity = week} 与 {@code datePart = weekOfYear}
 *       会给出互相对不上的分桶。</li>
 *   <li><b>没有 isoYear 陪着它就是个陷阱。</b>{@code 2027-01-01} 的 ISO 周序是 53，
 *       而那一周属于 <b>2026</b> 年。按「年 × 周序」分组会把它并进 2027 年的第 53 周 ——
 *       一个不存在的桶。要正确就得同时引入 {@code isoYear}，
 *       那是另一个概念，代价不该由这一个枚举顺手背上。</li>
 * </ol>
 *
 * <p>按 {@code HANDOFF.md §9} 写的「拿不准就不进」：代价不对称，
 * 进协议是永久的兼容包袱，不进只是让模型作者写一次 {@code expr.bindings}。
 * 留着这个缺口还有个额外好处 —— 六个分量在三个引擎上不会全是「直译」，
 * 「编号需要翻译」这件事才有东西可以证伪。
 */
public enum DatePart {

    /** 0..23。 */
    HOUR_OF_DAY("hourOfDay"),

    /** <b>1 = 周一 … 7 = 周日</b>（ISO-8601）。见类注释，这个编号是协议承诺的。 */
    DAY_OF_WEEK("dayOfWeek"),

    /** 1..31。 */
    DAY_OF_MONTH("dayOfMonth"),

    /** 1..366（闰年 366）。 */
    DAY_OF_YEAR("dayOfYear"),

    /** 1..12。 */
    MONTH_OF_YEAR("monthOfYear"),

    /** 1..4。 */
    QUARTER_OF_YEAR("quarterOfYear");

    private final String wire;
    DatePart(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static DatePart fromWire(String s) {
        for (DatePart v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
