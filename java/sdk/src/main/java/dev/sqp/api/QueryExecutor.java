package dev.sqp.api;

import dev.sqp.meta.ModelSpec;
import dev.sqp.model.Query;

/**
 * 执行引擎 SPI。
 *
 * <p>协议层与引擎层的唯一接缝。校验、行级安全注入、成本闸门都发生在
 * 调用它之前，因此实现者拿到的 {@link Query} 已经是<b>校验通过且已加固</b>的。
 */
public interface QueryExecutor {

    /**
     * @param query   已通过校验、且已注入行级安全谓词的查询
     * @param model   该查询所属的语义模型
     * @param queryId 由协议层分配的查询 ID
     */
    QueryResponse execute(Query query, ModelSpec model, String queryId);
}
