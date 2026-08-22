package dev.sqp.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.json.QueryReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSource;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.Query;
import dev.sqp.validate.Violations;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 响应要说得出<b>它是按哪一版模型算出来的</b>。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>{@code queryHash} 覆盖的是<b>请求</b>。模型改了关系声明、换了物理绑定，
 * 同一个请求还是同一个请求 —— 指纹不变，而<b>结果会变</b>。
 * 于是只按 {@code queryHash} 分键的缓存，在模型改完之后照样命中旧结果。
 *
 * <p>指纹不跟着模型走是刻意的（见设计稿 §9）：让它跟着走，等于每次改模型都
 * 把全部审计记录里的指纹作废，而那些指纹的用途正是「这两次查询是不是同一个」。
 * 所以修法是<b>另给一个字段</b>，缓存键变成 {@code (queryHash, modelVersion)}。
 *
 * <h2>null 必须看得见</h2>
 *
 * <p>模型从文件加载时没有版本。那时 {@code modelVersion} 是 null，
 * 意思是「这个部署说不出模型是哪一版」—— 于是<b>不能按模型版本分键</b>。
 *
 * <p>编一个（{@code ""}、{@code "1"}、时间戳）会让缓存以为自己是安全的。
 * 与 {@code bytesScanned} 恒为 0、{@code estimatedBytesScanned} 恒为
 * 4.2 GB 是同一类谎：一个看着像答案的非答案，比一个明说「不知道」危险得多。
 */
class ModelVersionReportingTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelSpec hotelTrade() throws Exception {
        return ModelSpecReader.fromPath(conformanceDir().resolve("model.hotel_trade.json"));
    }

    private static Query query(String json) throws Exception {
        return new QueryReader(new Violations()).read(M.readTree(json));
    }

    private static final String OK_QUERY = """
        { "model": "hotel_trade",
          "select": [ { "kind": "measure", "measure": "gmv", "agg": "sum", "as": "g" } ],
          "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
        """;

    private static final String BAD_QUERY = """
        { "model": "hotel_trade",
          "select": [ { "kind": "dimension", "field": "no_such_field", "as": "x" } ],
          "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
        """;

    private static final QueryExecutor ECHO = (q, m, id) -> QueryResponse.succeeded(
            id, "sha256:deadbeef", new QueryResult(List.of(), List.of()),
            QueryStats.withoutByteCount(0, false, null, null, 0L), List.of());

    private static ValidatingQueryService service(ModelRegistry reg) {
        return new ValidatingQueryService(reg, ECHO, null);
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void aVersionedModelIsReportedInTheEnvelope() throws Exception {
        var svc = service(new ModelRegistry().with(hotelTrade(), "7"));
        QueryResponse r = svc.submit(SubmitRequest.of(query(OK_QUERY)));

        assertTrue(r.succeeded());
        assertEquals("7", r.modelVersion());
        assertEquals(Optional.of("7"), r.modelVersionOpt());
    }

    /**
     * 从文件加载的模型没有版本，那就是 null —— <b>不编</b>。
     *
     * <p>这条守的是「说不出来」这件事本身要说得出来。
     */
    @Test
    void aModelWithoutAVersionReportsNullNotAFabricatedOne() throws Exception {
        var svc = service(new ModelRegistry().with(hotelTrade()));
        QueryResponse r = svc.submit(SubmitRequest.of(query(OK_QUERY)));

        assertTrue(r.succeeded());
        assertNull(r.modelVersion(),
                "文件加载的模型没有版本。给一个假的会让缓存以为自己能安全分键");
        assertEquals(Optional.empty(), r.modelVersionOpt());
    }

    /**
     * 校验失败的响应<b>也</b>要带版本。
     *
     * <p>「这个查询在模型 v7 上不合法」和「在 v8 上不合法」是两件事 ——
     * 模型加了个字段，同一个请求就可能变合法。缓存否定结果的调用方
     * 需要知道那条否定是针对哪一版的。
     */
    @Test
    void aRejectedQueryAlsoSaysWhichModelRejectedIt() throws Exception {
        var svc = service(new ModelRegistry().with(hotelTrade(), "7"));
        QueryResponse r = svc.submit(SubmitRequest.of(query(BAD_QUERY)));

        assertFalse(r.succeeded());
        assertFalse(r.violations().isEmpty());
        assertEquals("7", r.modelVersion(), "否定结果也要说清是哪一版给的");
    }

    /**
     * {@code explain} 也得给得出这一对。
     *
     * <p>否则「先 explain 看看贵不贵，再决定跑不跑」这条路上，
     * 前半段查不了缓存 —— 而那正是 explain 存在的场景。
     */
    @Test
    void explainCarriesTheSamePair() throws Exception {
        var svc = service(new ModelRegistry().with(hotelTrade(), "7"));

        ExplainResult ok = svc.explain(query(OK_QUERY));
        assertTrue(ok.valid());
        assertEquals("7", ok.modelVersion());
        assertNotNull(ok.queryHash());

        ExplainResult bad = svc.explain(query(BAD_QUERY));
        assertFalse(bad.valid());
        assertEquals("7", bad.modelVersion(), "被拒的 explain 也要说清是哪一版");
    }

    /**
     * 报出来的必须是<b>这次请求自己那份快照</b>的版本。
     *
     * <p>这是最容易写错的一处：从 {@code models.current()} 现取一份来问版本，
     * 读起来完全正常，而它报的是<b>另一版</b>。于是缓存拿着 v8 的标签
     * 存了一份 v7 算出来的结果 —— 比不报版本更糟，因为它看着是安全的。
     */
    @Test
    void theVersionIsTheOneThisRequestActuallyUsed() throws Exception {
        ModelSpec m = hotelTrade();
        AtomicInteger calls = new AtomicInteger();
        ModelSource flipping = () -> calls.getAndIncrement() == 0
                ? new ModelRegistry().with(m, "7")
                : new ModelRegistry().with(m, "8");

        var svc = new ValidatingQueryService(flipping, ECHO, null);
        QueryResponse r = svc.submit(SubmitRequest.of(query(OK_QUERY)));

        assertEquals("7", r.modelVersion(),
                "报的是别的快照的版本 —— 缓存会拿着 v8 的标签存一份 v7 的结果");
    }

    /** {@code withModelVersion} 不改原对象，也不会破坏信封的不变量。 */
    @Test
    void stampingIsACopyNotAMutation() throws Exception {
        QueryResponse base = QueryResponse.succeeded(
                "q", "h", new QueryResult(List.of(), List.of()), QueryStats.EMPTY, List.of());

        QueryResponse stamped = base.withModelVersion("7");
        assertNull(base.modelVersion(), "原对象不该被改");
        assertEquals("7", stamped.modelVersion());
        assertEquals(base.queryId(), stamped.queryId());
        assertEquals(base.status(), stamped.status());

        assertSame(stamped, stamped.withModelVersion("7"), "盖同一个版本不必再拷一份");
    }
}
