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
     * 前置语句。
     *
     * <p>入参是<b>协议中立的语义名</b>（{@code splitSize}），
     * 由这里映射成引擎原生名（{@code odps.sql.mapper.split.size}）。
     * 调用方永远不接触原生名，这是「换引擎不动调用方」的落点。
     */
    String preamble(Map<String, HintValue> hints);

    /**
     * 分区值格式化。
     *
     * <p>语义层的 {@code order_time: date} 到物理层可能是 {@code ds: yyyymmdd 字符串}。
     * 转换发生在这里，<b>调用方永远传标准日期</b> ——
     * 物理细节泄漏进语义层，等于把方言差异推给了每个调用方。
     */
    Object formatPartitionValue(PartitionKey key, Literal value);
}
