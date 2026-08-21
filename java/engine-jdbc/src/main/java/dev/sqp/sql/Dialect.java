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

    /** 时间截断到粒度起始。 */
    String truncate(String columnExpr, Granularity granularity, dev.sqp.meta.WeekStart weekStart);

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
