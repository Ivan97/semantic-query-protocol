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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 一次请求只看见<b>一个版本</b>的模型。
 *
 * <h2>这条守的是什么</h2>
 *
 * <p>{@code submit} 里，校验读一次模型、取模型去执行又读一次。模型从文件加载、
 * 进程一辈子不变的时候，这两次读必然一致，所以从来没人在意过。
 *
 * <p>接上 {@link dev.sqp.control.ModelStore} 之后就不一样了：控制面随时可能改模型，
 * 而这两次读之间<b>真的会有重载发生</b>。那时这条查询是
 * <b>按 A 校验、按 B 执行</b>的 —— 校验说「这个字段可过滤」，
 * 执行时那个字段已经换了物理列。SQL 合法、执行成功、结果不对，没有任何东西报错。
 *
 * <h2>怎么让它必然发生，而不是靠并发碰运气</h2>
 *
 * <p>用一个<b>每次调用都返回不同快照</b>的 {@link ModelSource}。
 * 实现只要多取一次，两次就一定不同 —— 于是这条用例是<b>确定的</b>，
 * 不是「跑一万遍希望撞上」。多线程测这种东西会漏，而漏掉的正是它要防的那次。
 *
 * <p>这也是 {@code ModelSource} 那句「一次请求只调一次 {@code current()}」
 * 唯一的执行者：接口本身强制不了，只能由这里守着。
 */
class SnapshotIsolationTest {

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

    private static Query query() throws Exception {
        return new QueryReader(new Violations()).read(M.readTree("""
            { "model": "hotel_trade",
              "select": [ { "kind": "measure", "measure": "gmv", "agg": "sum", "as": "g" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """));
    }

    /** 记下执行器实际拿到的那个模型对象。 */
    private record Captured(AtomicReference<ModelSpec> spec, QueryExecutor executor) {}

    private static Captured capturing() {
        AtomicReference<ModelSpec> seen = new AtomicReference<>();
        return new Captured(seen, (q, m, id) -> {
            seen.set(m);
            return QueryResponse.succeeded(id, "sha256:deadbeef",
                    new QueryResult(List.of(), List.of()),
                    QueryStats.withoutByteCount(0, false, null, null, 0L),
                    List.of());
        });
    }

    /**
     * 第一次给 A，之后一律给 B。
     *
     * <p>实现只要多取一次快照，执行器拿到的就是 B —— 而校验用的是 A。
     */
    private static ModelSource flipping(ModelRegistry first, ModelRegistry rest) {
        AtomicInteger calls = new AtomicInteger();
        return () -> calls.getAndIncrement() == 0 ? first : rest;
    }

    // ------------------------------------------------------------------ 用例

    /**
     * 校验和执行必须落在<b>同一份</b>快照上。
     *
     * <p>两份快照里的模型只在 {@code displayName} 上不同 ——
     * 刻意挑一个<b>不影响校验结果</b>的差别：如果挑一个会让校验失败的，
     * 那这条用例证明的就变成「校验拦住了」，而不是「两次读拿到了不同的东西」。
     */
    @Test
    void validationAndExecutionSeeTheSameModel() throws Exception {
        ModelSpec a = hotelTrade();
        ModelSpec b = renamed(a, "换过的");

        Captured cap = capturing();
        var svc = new ValidatingQueryService(
                flipping(new ModelRegistry().with(a), new ModelRegistry().with(b)),
                cap.executor(), null);

        QueryResponse resp = svc.submit(SubmitRequest.of(query()));

        assertTrue(resp.succeeded(), "查询本身是合法的");
        // 断言 displayName 而不是 assertSame：两份快照只在这一处不同，
        // 所以它足以判定用的是哪一份 —— 而 assertSame 失败时会把整个
        // ModelSpec 打两遍（几千字符），真正的信息淹在里面。
        assertEquals(a.displayName(), cap.spec().get().displayName(),
                "执行器拿到的模型不是校验时那一份 —— 这条查询是按 A 校验、按 B 执行的。"
                + " 一次请求只该取一次 ModelSource.current()");
    }

    /**
     * 校验通过之后模型被删掉了。
     *
     * <p>多取一次快照的实现在这里会直接抛 {@code NoSuchElementException} ——
     * 一个 500，而不是一个错误信封。而它<b>本来就不该发生</b>：
     * 这条请求已经在它自己那份快照里确认过模型存在了。
     */
    @Test
    void aModelDeletedMidRequestDoesNotBlowUpTheRequest() throws Exception {
        ModelSpec a = hotelTrade();

        Captured cap = capturing();
        var svc = new ValidatingQueryService(
                flipping(new ModelRegistry().with(a), new ModelRegistry()),  // 第二份是空的
                cap.executor(), null);

        QueryResponse resp = assertDoesNotThrow(
                () -> svc.submit(SubmitRequest.of(query())),
                "请求在自己那份快照里已经确认过模型存在，不该因为别人改了模型而炸掉");
        assertTrue(resp.succeeded());
        assertEquals(a.displayName(), cap.spec().get().displayName());
    }

    /**
     * {@code harden}（SQL 预览走的那条）也只取一次。
     *
     * <p>预览如果基于另一份快照，展示的就不是实际会执行的那个查询 ——
     * 而使用者恰恰拿它来确认行级安全有没有生效。
     */
    @Test
    void hardenTakesExactlyOneSnapshot() throws Exception {
        ModelSpec a = hotelTrade();
        AtomicInteger calls = new AtomicInteger();
        ModelSource counted = () -> {
            calls.incrementAndGet();
            return new ModelRegistry().with(a);
        };
        var svc = new ValidatingQueryService(counted, capturing().executor(), null);

        svc.harden(query());
        assertEquals(1, calls.get(), "harden 取了 " + calls.get() + " 次快照");
    }

    @Test
    void validateAndExplainEachTakeExactlyOneSnapshot() throws Exception {
        ModelSpec a = hotelTrade();
        AtomicInteger calls = new AtomicInteger();
        ModelSource counted = () -> {
            calls.incrementAndGet();
            return new ModelRegistry().with(a);
        };
        var svc = new ValidatingQueryService(counted, capturing().executor(), null);

        svc.validate(query());
        assertEquals(1, calls.get(), "validate 取了 " + calls.get() + " 次");

        calls.set(0);
        svc.explain(query());
        assertEquals(1, calls.get(), "explain 取了 " + calls.get() + " 次");

        calls.set(0);
        svc.submit(SubmitRequest.of(query()));
        assertEquals(1, calls.get(), "submit 取了 " + calls.get() + " 次");
    }

    /** 快照拿到手之后不会在脚下变 —— {@code with} 返回新的一份，不改原来那份。 */
    @Test
    void aSnapshotIsNotMutatedByLaterWrites() throws Exception {
        ModelRegistry snapshot = new ModelRegistry().with(hotelTrade());
        ModelRegistry later = snapshot.with(renamed(hotelTrade(), "后来的"));

        assertEquals(1, snapshot.size());
        assertEquals(1, later.size());
        assertEquals(hotelTrade().displayName(),
                snapshot.get("hotel_trade").orElseThrow().displayName());
        assertEquals("后来的", later.get("hotel_trade").orElseThrow().displayName());
    }

    private static ModelSpec renamed(ModelSpec m, String displayName) {
        return new ModelSpec(m.name(), displayName, m.fields(), m.operators(), m.limits(),
                m.rowFilter(), m.engine(), m.weekStart(), m.physical(), m.grain(), m.comparePolicy());
    }
}
