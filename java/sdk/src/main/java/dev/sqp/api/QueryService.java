package dev.sqp.api;

import dev.sqp.model.Query;
import dev.sqp.validate.ValidationResult;

import java.util.function.Consumer;

/**
 * 查询执行接口。
 *
 * <p><b>六个方法，零重载。</b>这是刻意的：每个端点一种形状，每个方法的名字
 * 自身就说清了它做什么。
 *
 * <p>反面教材有两类，都出现在真实的生产接口里：
 * <ul>
 *   <li>语义不明的重载 —— {@code query(P)} 与 {@code queryDetail(P)} 签名完全相同、
 *       文档全空，调用方只能自己造一个 {@code int methodType} 参数去分发</li>
 *   <li>组合爆炸的重载 —— 每多一个正交维度（是否 debug、是否分组、指定哪个库）
 *       就重载一轮，单个接口膨胀到 9 个乃至 20 个方法</li>
 * </ul>
 *
 * <p>本接口把那些正交维度全部收进 {@link Query} 的字段里。加能力靠加字段，
 * 签名保持稳定 —— 这正是参数对象化的全部意义。
 */
public interface QueryService {

    /**
     * 提交查询。
     *
     * <p>在 {@code query.options().waitMs()} 内查完则内联返回结果
     * （{@link QueryStatus#SUCCEEDED}），否则返回 {@link QueryStatus#RUNNING}，
     * 由调用方转 {@link #get} 轮询或 {@link #watch} 订阅。
     *
     * <p><b>两条路径的返回类型完全一致</b>，因此客户端只有一套解析逻辑。
     */
    QueryResponse submit(SubmitRequest request);

    /** 取回查询的当前状态与结果。 */
    QueryResponse get(String queryId);

    /**
     * 订阅进度。回调随状态变化触发，直到 {@link QueryStatus#terminal()} 为止。
     * 对应 HTTP 绑定的 SSE 端点与 gRPC 的 server-streaming。
     */
    void watch(String queryId, Consumer<QueryResponse> onUpdate);

    /**
     * 取消执行中的查询。
     *
     * <p>跑飞的查询必须能杀掉，这是运维底线。一个没有取消语义的分析接口，
     * 意味着任何一次误操作都只能等它自己烧完集群资源。
     */
    QueryResponse cancel(String queryId);

    /** 只校验，不执行。一次返回全部问题，而不是首个。 */
    ValidationResult validate(Query query);

    /** 返回计划与成本预估，不执行。 */
    ExplainResult explain(Query query);
}
