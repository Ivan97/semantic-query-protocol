package dev.sqp.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.model.Query;
import dev.sqp.validate.ErrorCategory;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.QueryValidator;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code submit} 的失败信封。
 *
 * <p>「一次报全部问题」是本协议列在不变量表里的一条，而 {@code submit}
 * 这条路此前<b>违反它</b>：校验器把全部问题都收集好了，信封只有单数的
 * {@code error}，于是 {@code violations.get(0)} 一取就丢了其余的。
 * 直接调 SDK 的人只能修一个、重提、再撞下一个 —— 正是这个仓库反复批评的挤牙膏。
 *
 * <p>控制台看不出这个问题，因为它<b>自己另外跑了一遍校验器</b>取 violations，
 * 压根没读信封里的那一份。一条规则被绕过去之后还能显得正常，
 * 是本仓库第五轮就记下的形状。
 */
class SubmitEnvelopeTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ValidatingQueryService service() throws Exception {
        ModelRegistry reg = new ModelRegistry().with(
                ModelSpecReader.fromPath(conformanceDir().resolve("model.hotel_trade.json")));
        // 执行器永远走不到 —— 这些用例全都在校验那一步就失败了
        QueryExecutor never = (q, m, id) -> {
            throw new AssertionError("不该走到执行：查询是无效的");
        };
        return new ValidatingQueryService(reg, never, null);
    }

    /** 三处各自独立的错误，一次全给出来。 */
    private static final String THREE_PROBLEMS = """
        { "model": "hotel_trade",
          "select": [
            { "kind": "dimension", "field": "no_such_field", "as": "a" },
            { "kind": "dimension", "field": "city", "as": "" },
            { "kind": "measure", "measure": "gmv", "agg": "countDistinct", "as": "g" } ],
          "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
        """;

    private static Query parse(String json) throws Exception {
        // 直接构造 DTO：这些查询结构上是合法的，问题都在语义层，
        // 所以读取器不会拦，正好能走到 submit 的校验分支
        return new dev.sqp.json.QueryReader(new dev.sqp.validate.Violations())
                .read(M.readTree(json));
    }

    @Test
    void submitReportsEveryViolationNotJustTheFirst() throws Exception {
        QueryResponse resp = service().submit(SubmitRequest.of(parse(THREE_PROBLEMS)));

        assertFalse(resp.succeeded());
        assertEquals(QueryStatus.FAILED, resp.status());

        List<String> codes = resp.violations().stream().map(SqpError::code).toList();
        assertEquals(List.of(ErrorCode.FIELD_NOT_FOUND,
                             ErrorCode.ALIAS_EMPTY,
                             ErrorCode.AGG_NOT_ALLOWED), codes,
                "三个问题各自独立，应当一次全报出来: " + codes);

        // target 必须逐条指到各自的位置 —— 否则前端没法把三个错分别高亮
        assertEquals(List.of("/select/0/field", "/select/1/as", "/select/2/agg"),
                resp.violations().stream().map(SqpError::target).toList());
    }

    /**
     * 老客户端只读 {@code error}，必须仍然拿得到东西，而且是<b>同一条</b>。
     *
     * <p>这是加字段而不是把 {@code error} 改成列表的全部理由。两处不一致的话，
     * 读 error 的和读 violations 的会看到两个不同的故事。
     */
    @Test
    void theSingularErrorStaysAndIsTheFirstViolation() throws Exception {
        QueryResponse resp = service().submit(SubmitRequest.of(parse(THREE_PROBLEMS)));

        SqpError headline = resp.errorOpt().orElseThrow();
        assertEquals(resp.violations().get(0), headline);
        assertEquals(ErrorCategory.INVALID_REQUEST, headline.category());
        assertFalse(headline.retryable(), "查询写错了，重试一万次还是同样的输入");

        // traceId 逐条都带上 —— 三条属于同一次 submit
        assertEquals(1, resp.violations().stream().map(SqpError::traceId).distinct().count());
        assertEquals(resp.queryId(), headline.traceId());
    }

    /**
     * 不变量由构造器强制，不是靠工厂方法自觉。
     *
     * <p>非法状态不可表示 —— 这条在 {@code Predicate} / {@code Bound} 上已经是
     * 本仓库的做法，信封没有理由例外。
     */
    @Test
    void anInconsistentEnvelopeCannotBeConstructed() {
        SqpError a = new SqpError("A", ErrorCategory.INVALID_REQUEST, "a", "/a", false, "t");
        SqpError b = new SqpError("B", ErrorCategory.INVALID_REQUEST, "b", "/b", false, "t");

        assertThrows(IllegalArgumentException.class, () -> new QueryResponse(
                "q", "h", null, QueryStatus.FAILED, null, null, List.of(), a, List.of(b)),
                "error 与 violations[0] 不一致时必须拒绝构造");

        assertThrows(IllegalArgumentException.class, () -> new QueryResponse(
                "q", "h", null, QueryStatus.FAILED, null, null, List.of(), null, List.of(a)),
                "有 violations 却没有 error，等于让老客户端看到一个没有原因的失败");

        assertThrows(IllegalArgumentException.class,
                () -> QueryResponse.invalid("q", "h", List.of()),
                "invalid() 至少要有一条");
    }

    /**
     * 引擎故障仍然是单数：{@code violations} 为空。
     *
     * <p>「查询写错了 5 处」与「集群挂了」不该被压成同一种形状 ——
     * 前者要逐条改，后者只能重试。
     */
    @Test
    void engineFailuresCarryNoViolations() {
        SqpError boom = new SqpError("ENGINE_UNAVAILABLE", ErrorCategory.UNAVAILABLE,
                                     "cluster down", null, true, "t");
        QueryResponse resp = QueryResponse.failed("q", "h", boom);

        assertTrue(resp.violations().isEmpty(),
                "引擎故障不是校验问题，violations 应当为空");
        assertEquals(boom, resp.errorOpt().orElseThrow());
        assertTrue(resp.errorOpt().orElseThrow().retryable());
    }

    /** 成功与运行中都不带 violations —— 免得调用方去翻一个恒空的字段。 */
    @Test
    void successfulAndRunningResponsesCarryNoViolations() {
        assertTrue(QueryResponse.running("q", "h").violations().isEmpty());
        assertTrue(QueryResponse.succeeded("q", "h", null, QueryStats.EMPTY, List.of())
                                .violations().isEmpty());
    }

    /**
     * 校验通过时执行器才会被调用 —— 顺带钉住「校验是不可绕过的一步」。
     *
     * <p>这里的执行器一被调用就抛，所以上面那些用例只要有一条漏过了校验，
     * 表现就是 AssertionError 而不是一个看着正常的失败信封。
     */
    @Test
    void theValidatorRunsBeforeTheExecutor() throws Exception {
        QueryResponse resp = service().submit(SubmitRequest.of(parse(THREE_PROBLEMS)));
        assertEquals(3, resp.violations().size());
    }
}
