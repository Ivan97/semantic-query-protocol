package dev.sqp.api;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 同步与异步共用的信封。
 *
 * <p>这是整个接口设计的关键：{@code submit} 无论查完没查完，都返回<b>同一个
 * 结构</b>。调用方只需要一套解析逻辑，快查询只是永远走不到轮询分支而已。
 *
 * <p>对比反面做法：设一个布尔开关切换引擎，然后返回值的含义整个变掉 ——
 * 原本装数据的字段变成空的，转而去看另外两个字段。同一个方法签名下藏着
 * 两种语义，调用方无从防御。
 *
 * @param queryHash 规范形式的确定性指纹。用于结果缓存、并发查询合并、
 *                  以及审计时快速判定「这两次查询是不是同一个」。
 */
public record QueryResponse(
        String queryId,
        String queryHash,
        QueryStatus status,
        QueryResult result,
        QueryStats stats,
        List<Warning> warnings,
        SqpError error) {

    public QueryResponse {
        Objects.requireNonNull(queryId, "QueryResponse.queryId");
        Objects.requireNonNull(status, "QueryResponse.status");
        warnings = List.copyOf(warnings == null ? List.of() : warnings);
        if (stats == null) stats = QueryStats.EMPTY;
    }

    public boolean succeeded() { return status == QueryStatus.SUCCEEDED; }

    public Optional<QueryResult> resultOpt() { return Optional.ofNullable(result); }
    public Optional<SqpError> errorOpt()     { return Optional.ofNullable(error); }

    public static QueryResponse running(String queryId, String hash) {
        return new QueryResponse(queryId, hash, QueryStatus.RUNNING, null, QueryStats.EMPTY, List.of(), null);
    }

    public static QueryResponse succeeded(String queryId, String hash, QueryResult r,
                                          QueryStats s, List<Warning> w) {
        return new QueryResponse(queryId, hash, QueryStatus.SUCCEEDED, r, s, w, null);
    }

    public static QueryResponse failed(String queryId, String hash, SqpError e) {
        return new QueryResponse(queryId, hash, QueryStatus.FAILED, null, QueryStats.EMPTY, List.of(), e);
    }
}
