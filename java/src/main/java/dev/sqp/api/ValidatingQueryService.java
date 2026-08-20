package dev.sqp.api;

import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.Predicate;
import dev.sqp.model.Query;
import dev.sqp.validate.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 参考实现：把校验、行级安全、成本闸门串成一条不可绕过的管道，
 * 再把执行委托给 {@link QueryExecutor}。
 *
 * <p>这个类存在的意义是把顺序钉死。三道关卡中的任何一道，如果留给
 * 每个调用点自己去挂，就一定会有地方漏挂 —— 而漏挂行级安全的后果是无声的越权。
 */
public final class ValidatingQueryService implements QueryService {

    private final ModelRegistry registry;
    private final QueryValidator validator;
    private final QueryExecutor executor;
    private final RowFilterProvider rowFilters;

    /** 行级安全谓词来源。按 actor 解析出该主体可见的行范围。 */
    public interface RowFilterProvider {
        /** @return 需要与用户谓词做 AND 的谓词；无限制时返回 null */
        Predicate forActor(ModelSpec model, String actor);
    }

    private final Map<String, QueryResponse> byIdempotencyKey = new ConcurrentHashMap<>();

    public ValidatingQueryService(ModelRegistry registry, QueryExecutor executor,
                                  RowFilterProvider rowFilters) {
        this.registry = Objects.requireNonNull(registry);
        this.executor = Objects.requireNonNull(executor);
        this.validator = new QueryValidator(registry);
        this.rowFilters = rowFilters == null ? (m, a) -> null : rowFilters;
    }

    @Override
    public QueryResponse submit(SubmitRequest request) {
        Query q = request.query();
        String hash = queryHash(q);

        // 幂等：重试不会重复发起一次五分钟的扫描。
        if (request.idempotencyKey() != null) {
            QueryResponse prior = byIdempotencyKey.get(request.idempotencyKey());
            if (prior != null) return prior;
        }

        ValidationResult vr = validator.validate(q);
        if (!vr.valid()) {
            String qid = newQueryId();
            return QueryResponse.failed(qid, hash, SqpError.from(vr.violations().get(0), qid));
        }

        ModelSpec model = registry.get(q.model()).orElseThrow();

        // 行级安全：始终 AND 进去，在校验之后、下推之前。不可跳过。
        Query hardened = withRowFilter(q, model);

        QueryResponse resp = executor.execute(hardened, model, newQueryId());
        if (request.idempotencyKey() != null) byIdempotencyKey.put(request.idempotencyKey(), resp);
        return resp;
    }

    private Query withRowFilter(Query q, ModelSpec model) {
        Predicate rf = model.rowFilter() != null
                ? model.rowFilter()
                : rowFilters.forActor(model, q.context().actor());
        if (rf == null) return q;

        Predicate combined = q.where() == null
                ? rf
                : new Predicate.And(List.of(q.where(), rf));
        return new Query(q.model(), q.select(), combined, q.orderBy(),
                         q.page(), q.context(), q.options());
    }

    @Override public QueryResponse get(String queryId)    { throw new UnsupportedOperationException("wire to your engine"); }
    @Override public QueryResponse cancel(String queryId) { throw new UnsupportedOperationException("wire to your engine"); }

    @Override
    public void watch(String queryId, Consumer<QueryResponse> onUpdate) {
        throw new UnsupportedOperationException("wire to your engine");
    }

    @Override
    public ValidationResult validate(Query query) {
        return validator.validate(query);
    }

    @Override
    public ExplainResult explain(Query query) {
        ValidationResult vr = validator.validate(query);
        if (!vr.valid()) {
            return new ExplainResult(false, vr.violations(), null, 0, 0, queryHash(query));
        }
        return new ExplainResult(true, List.of(), "(plan omitted in reference impl)",
                                 0, 0, queryHash(query));
    }

    // ------------------------------------------------------------------ hash

    /**
     * 规范形式的确定性指纹。
     *
     * <p>紧凑形式脱糖后与等价的规范形式必须产生<b>相同的 hash</b> ——
     * 这也是「紧凑 → 规范必须是确定性全函数」这条规则的实际收益之一。
     */
    static String queryHash(Query q) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(canonicalString(q).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("sha256:");
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 只覆盖语义段：context 与 options 不参与指纹，因为它们不改变结果。 */
    private static String canonicalString(Query q) {
        return q.model() + "|" + q.select() + "|" + q.where() + "|" + q.orderBy() + "|" + q.page();
    }

    private static String newQueryId() {
        return "q_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }
}
