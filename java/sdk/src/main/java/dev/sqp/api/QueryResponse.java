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
 * @param queryHash  规范形式的确定性指纹。用于结果缓存、并发查询合并、
 *                   以及审计时快速判定「这两次查询是不是同一个」。
 *                   <b>它单独不是一个安全的缓存键</b> —— 见 {@code modelVersion}。
 * @param modelVersion 这次结果是<b>按哪一版模型</b>算出来的，可能为 null。
 *                   指纹覆盖的是<b>请求</b>：模型改了关系声明、换了物理绑定，
 *                   同一个请求还是同一个请求，{@code queryHash} 不变 ——
 *                   而结果会变。所以缓存键是 {@code (queryHash, modelVersion)}。
 *                   <p><b>null 必须看得见。</b> 模型从文件加载时它就是 null，
 *                   意思是「这个部署说不出模型是哪一版」，于是<b>不能按模型版本
 *                   分键</b>。编一个（""、"1"、时间戳）会让缓存以为自己安全 ——
 *                   与 {@code bytesScanned} 恒为 0 是同一类谎。
 * @param error      头条错误。引擎故障（超时、SQL 被拒）天然只有一条。
 * @param violations 校验失败时的<b>全部</b>问题；引擎故障时为空。
 *                   <b>不变量：非空时 {@code violations.get(0)} 必须就是
 *                   {@code error}</b> —— 见构造器，写不一致会直接抛。
 */
public record QueryResponse(
        String queryId,
        String queryHash,
        String modelVersion,
        QueryStatus status,
        QueryResult result,
        QueryStats stats,
        List<Warning> warnings,
        SqpError error,
        List<SqpError> violations) {

    /**
     * <p>「一次报全部问题」是本协议的不变量之一，而这个信封此前<b>装不下第二条</b>：
     * 只有单数的 {@code error}。校验器早就把全部问题收集好了，是到这一层被
     * {@code violations.get(0)} 截掉的 —— 于是直接调 {@code submit} 的人
     * 修一个、重提、再撞下一个。
     *
     * <p>加字段而不是把 {@code error} 改成列表：老客户端只读 {@code error}
     * 仍然工作，而「查询写错了 5 处」与「集群挂了」也不至于被压成同一种形状。
     *
     * <p>两者一致性<b>在这里强制</b>，不是靠工厂方法自觉 —— 非法状态不可表示。
     */
    public QueryResponse {
        Objects.requireNonNull(queryId, "QueryResponse.queryId");
        Objects.requireNonNull(status, "QueryResponse.status");
        warnings = List.copyOf(warnings == null ? List.of() : warnings);
        violations = List.copyOf(violations == null ? List.of() : violations);
        if (stats == null) stats = QueryStats.EMPTY;
        if (!violations.isEmpty() && !violations.get(0).equals(error)) {
            throw new IllegalArgumentException(
                    "violations 非空时，error 必须是它的第一条 —— 否则读 error 的"
                    + "老客户端与读 violations 的新客户端会看到两个不同的故事。"
                    + " error=" + error + " violations[0]=" + violations.get(0));
        }
    }

    public boolean succeeded() { return status == QueryStatus.SUCCEEDED; }

    /**
     * 盖上模型版本。
     *
     * <p>执行器不知道版本 —— 它拿到的是一个 {@code ModelSpec}，
     * 而版本属于<b>快照</b>。所以由持有快照的那一层来盖，
     * 也就是 {@code ValidatingQueryService}。
     *
     * <p>做成拷贝而不是让执行器多收一个参数：执行器接口是给别人实现的，
     * 每加一个它不需要知道的参数，就多一处可以填错的地方。
     */
    public QueryResponse withModelVersion(String version) {
        if (Objects.equals(version, modelVersion)) return this;
        return new QueryResponse(queryId, queryHash, version, status, result, stats,
                                 warnings, error, violations);
    }

    /** 说不出模型版本的部署会返回空 —— 那时缓存不能按模型版本分键。 */
    public Optional<String> modelVersionOpt() { return Optional.ofNullable(modelVersion); }

    public Optional<QueryResult> resultOpt() { return Optional.ofNullable(result); }
    public Optional<SqpError> errorOpt()     { return Optional.ofNullable(error); }

    public static QueryResponse running(String queryId, String hash) {
        return new QueryResponse(queryId, hash, null, QueryStatus.RUNNING, null, QueryStats.EMPTY,
                                 List.of(), null, List.of());
    }

    public static QueryResponse succeeded(String queryId, String hash, QueryResult r,
                                          QueryStats s, List<Warning> w) {
        return new QueryResponse(queryId, hash, null, QueryStatus.SUCCEEDED, r, s, w,
                                 null, List.of());
    }

    /** 单条失败 —— 引擎故障走这条：超时、SQL 被拒、连不上，都只有一条。 */
    public static QueryResponse failed(String queryId, String hash, SqpError e) {
        return new QueryResponse(queryId, hash, null, QueryStatus.FAILED, null, QueryStats.EMPTY,
                                 List.of(), e, List.of());
    }

    /**
     * 校验失败 —— <b>全部</b>问题一次给出。
     *
     * <p>{@code error} 取第一条，让只读 {@code error} 的调用方仍然拿得到东西。
     */
    public static QueryResponse invalid(String queryId, String hash, List<SqpError> violations) {
        if (violations == null || violations.isEmpty()) {
            throw new IllegalArgumentException("invalid() 至少要有一条 violation");
        }
        return new QueryResponse(queryId, hash, null, QueryStatus.FAILED, null, QueryStats.EMPTY,
                                 List.of(), violations.get(0), violations);
    }
}
