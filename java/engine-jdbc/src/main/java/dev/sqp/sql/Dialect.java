package dev.sqp.sql;

import dev.sqp.meta.EngineSpec;
import dev.sqp.meta.PartitionKey;
import dev.sqp.model.*;

import java.util.List;
import java.util.Map;

/**
 * 方言。<b>引擎层内部的一层，不是协议的一部分</b>。
 *
 * <p>但有一样东西必须从这里冒泡到协议层：{@link #engineSpec()}。
 * 能力声明决定了「这个查询能不能被表达」，而那是校验期的问题，不是运行期的 ——
 * 让引擎在运行时抛一个 {@code ODPS-0130071: Semantic analysis exception}，
 * 远不如在校验期告诉调用方「这个引擎不支持 NULLS LAST」。
 *
 * <p>因此引擎画像不该是手写的 JSON，而应当由 Dialect 实现自己给出：
 * 声明的能力与实际能生成的 SQL 由同一份代码负责，不会漂移。
 */
public interface Dialect {

    String family();

    /**
     * 本方言的引擎画像。
     *
     * <p>协议层据此拒绝表达不了的查询、或对可模拟的能力发出告警。
     * 这是 Dialect 唯一暴露给协议层的东西。
     */
    EngineSpec engineSpec();

    /**
     * 本引擎在需要舍入 decimal 时用的模式。
     *
     * <p><b>这是方言对自己引擎的声明，不是测出来的</b> —— JDBC 没有这个信息，
     * {@code ResultSetMetaData} 一个字都不说。与能力声明同一个道理：
     * 引擎知识由最清楚它的那一层给出，而不是让调用方去猜。
     *
     * <p>MySQL 与 Postgres 的 decimal 舍入都是 half-up（远离零），
     * 所以默认值就是它。行为不同的方言必须覆盖 —— 报错了的声明比没有声明更糟。
     */
    default String roundingMode() {
        return "HALF_UP";
    }

    /** 标识符引用。 */
    String quote(String identifier);

    /**
     * 把 {@code LIKE ... ESCAPE} 的单字符转义符渲染成本方言的字符串字面量。
     *
     * <p>存在的理由是一次真实的跨引擎失败：这段逻辑本来写死在 SqlBuilder 里，
     * 把反斜杠渲染成 {@code '\\'} —— 那是 MySQL 与 Hive 系的语义
     * （字符串字面量里反斜杠是转义符，要写两遍）。Postgres 在
     * {@code standard_conforming_strings=on} 下不认这一套：{@code '\\'} 是
     * <b>两个字符</b>，而 ESCAPE 只接受单字符，直接报
     * {@code 22025 invalid escape string}。
     *
     * <p>字符串字面量的转义规则本身就是方言差异，属于「① 纯语法差异」那一类，
     * 写在共享代码里迟早撞上。默认实现按反斜杠需要加倍处理
     * （MySQL / MaxCompute 都是这样），不需要的方言覆盖它。
     *
     * <p>入参已经过白名单校验：单字符、且不是引号。
     */
    default String escapeCharLiteral(String ch) {
        return "'" + (ch.equals("\\") ? "\\\\" : ch) + "'";
    }

    /**
     * 中性函数的翻译。<b>计算字段</b>（{@link dev.sqp.meta.FieldExpr}）落到这里。
     *
     * <p>实现<b>必须</b>写成对 {@link Fn} 的穷尽 switch 且不带 {@code default} ——
     * 闭集里新加一个函数时，三个方言应当同时编译失败。用 {@code default} 兜住，
     * 新函数就会在运行期变成「引擎报语法错」或者更糟：翻译成一个近似实现。
     *
     * <p>翻译不了的函数在这里<b>抛异常</b>，这条路正常走不到：模型装载期的 lint
     * 已经按 {@link #engineSpec()} 里的函数支持度拒绝过了。抛出来是为了让
     * 「画像说支持、实现其实没写」这种漂移大声暴露，而不是悄悄返回一段错 SQL。
     *
     * <p>实参已经渲染好：字段引用变成了列表达式，模型常量变成了内联字面量。
     * 需要常量原值的（Postgres 拆 JSON 路径）走 {@link FnArg#constString()}。
     */
    String function(Fn fn, List<FnArg> args);

    /**
     * 把一个<b>模型常量</b>渲染成本方言的 SQL 字面量。
     *
     * <p><b>这里是内联而不是绑参，说明一下为什么。</b>SqlBuilder 的不变量是
     * 「请求来的值绝不进入 SQL 文本」—— 模型常量不是请求来的值，它和表名、列名
     * 一样是被治理、被评审、被版本化的服务端配置，而那两样本来就是内联的。
     *
     * <p>技术上也必须内联：Postgres 的 JSON 路径要在生成期拆成变长的 key 列表，
     * 而且同一个计算表达式会同时出现在 SELECT 与 GROUP BY 里 —— 那两处复用的是
     * <b>同一个字符串</b>，里面若含占位符，参数就得跟着复制一份，
     * 一旦漏掉就是参数错位这种最难查的静默错误。
     *
     * <p>防线不止一道：字符常量在<b>装载期</b>就过了一遍字符白名单
     * （引号、反斜杠、控制字符一律拒绝），这里再按方言正确转义。
     */
    default String constant(Literal l) {
        return switch (l) {
            case Literal.Str s -> stringLiteral(s.v());
            case Literal.Int64 i -> String.valueOf(i.v());
            case Literal.Decimal d -> d.v();
            case Literal.Bool b -> b.v() ? "TRUE" : "FALSE";
            // 装载期只放行 string / int / decimal / bool，走到这里是编码错误
            case Literal.Date d -> throw new IllegalArgumentException(
                    "date constants are not allowed in a model expression");
            case Literal.Timestamp t -> throw new IllegalArgumentException(
                    "timestamp constants are not allowed in a model expression");
            case Literal.Null n -> throw new IllegalArgumentException(
                    "null constants are not allowed in a model expression");
            case Literal.Relative r -> throw new IllegalArgumentException(
                    "relative-time constants are not allowed in a model expression");
        };
    }

    /**
     * 字符串字面量。默认按反斜杠需要加倍处理（MySQL / MaxCompute 都是这样）。
     *
     * <p>与 {@link #escapeCharLiteral} 同一处方言差异的两个落点：
     * Postgres 在 {@code standard_conforming_strings=on} 下反斜杠就是它自己，
     * 加倍会凭空多出一个字符。
     */
    default String stringLiteral(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /**
     * 按 ISO-8601 时长平移一个时间表达式。
     *
     * <p>同环比要把<b>上期的桶标签</b>平移到当期的位置上，好让两边对得齐。
     * 过滤边界那一半不走这里 —— 那些是字面量，在 Java 里算好当参数绑，
     * 零方言分歧。<b>只有桶标签绕不开 SQL 里的日期算术。</b>
     *
     * <p>实现必须按 {@link Durations#steps} 给出的顺序逐步施加：
     * 先月、再日、最后秒。顺序或分组变了，钳位结果就与 Java 侧算出来的
     * 过滤边界对不上 —— 后果是当期与上期<b>错开一个桶</b>，
     * 数字全都在，而且全都是错的。
     *
     * @param forward true 往后移，false 往前回溯
     */
    String shift(String columnExpr, String isoDuration, boolean forward);

    /** 时间截断到粒度起始。 */
    String truncate(String columnExpr, Granularity granularity, dev.sqp.meta.WeekStart weekStart);

    /**
     * 时间分量抽取 —— 返回一个整数，不是截断后的时间值。
     *
     * <p>两条硬要求，都是<b>结果值层面</b>的，光看生成的 SQL 合不合法看不出来：
     *
     * <ol>
     *   <li><b>返回整数类型</b>。Postgres 的 {@code EXTRACT} 给的是 {@code numeric}，
     *       MySQL 给的是整数 —— 不显式转换，两个引擎的列类型自述就对不上，
     *       而两边都「成功」了。</li>
     *   <li><b>{@code DAY_OF_WEEK} 必须是 ISO 编号（1 = 周一 … 7 = 周日）</b>。
     *       各引擎的原生基准两两不同，直接调「那个函数」会让同一条查询
     *       在两个引擎上返回不同的数字。见 {@link DatePart} 的类注释。</li>
     * </ol>
     */
    String datePart(String columnExpr, DatePart part);

    /** 聚合函数。 */
    String aggregate(Agg agg, String columnExpr);

    /**
     * 排序子句。
     *
     * <p>NULL 位置是能力差异的重灾区：多数引擎没有原生 {@code NULLS FIRST/LAST}，
     * 声明为 {@code emulated} 的方言要在这里给出<b>语义等价</b>的写法。
     */
    String orderTerm(String expr, SortDirection direction, NullOrder nulls);

    /** 分页。游标由方言自己编解码 —— 这正是游标相对 offset 的适配优势所在。 */
    String pagination(Page page, List<Object> parameters);

    /**
     * 下一页游标；没有下一页时返回 {@code null}。
     *
     * <p>与 {@link #pagination} 成对：能解就得能编，否则分页只做了一半 ——
     * 调用方拿得到第一页，却永远拿不到第二页。
     *
     * <p>游标的内部结构<b>只有方言认识</b>。协议承诺原样传回，
     * 不承诺它是什么 —— MySQL 这里编的是行偏移，MaxCompute 编的是
     * instance id 加偏移，调用方两者都不该解析。
     *
     * <p>默认返回 {@code null}：不支持续页的方言什么都不必做，
     * 而不是被迫编一个假游标出来。
     */
    default String nextCursor(Page page, long returnedRows) {
        return null;
    }

    /**
     * 前置语句。
     *
     * <p>入参是<b>协议中立的语义名</b>（{@code splitSize}），
     * 由这里映射成引擎原生名（{@code odps.sql.mapper.split.size}）。
     * 调用方永远不接触原生名，这是「换引擎不动调用方」的落点。
     *
     * <p>只适用于「提示确实是独立语句」的引擎（MaxCompute 的 {@code SETTINGS}）。
     * 提示是语句内部成分的引擎，用 {@link #selectHints} 而不是这里。
     */
    String preamble(Map<String, HintValue> hints);

    /**
     * 紧跟 {@code SELECT} 关键字之后的提示片段；无提示时返回空串。
     *
     * <p>存在的理由是一次真实的静默失败：MySQL 的优化器提示<b>必须</b>写在
     * {@code SELECT} 之后（{@code SELECT /*+ ... *​/ col ...}）。当初把它当成
     * 前置语句放在 {@code SELECT} 之前，MySQL 会把它解析成一条普通注释 ——
     * 语句照常执行、结果照常正确、<b>提示被丢掉且没有任何迹象</b>。
     *
     * <p>于是提示走完了「白名单声明 → 校验 → 中立名映射成原生名」整条链路，
     * 最后一步无声地作废。这正是协议反复要挡的那种失败。
     *
     * <p>返回值若非空必须自带尾随空格，调用方直接拼接。
     */
    default String selectHints(Map<String, HintValue> hints) {
        return "";
    }

    /**
     * 分区值格式化。
     *
     * <p>语义层的 {@code order_time: date} 到物理层可能是 {@code ds: yyyymmdd 字符串}。
     * 转换发生在这里，<b>调用方永远传标准日期</b> ——
     * 物理细节泄漏进语义层，等于把方言差异推给了每个调用方。
     */
    Object formatPartitionValue(PartitionKey key, Literal value);
}
