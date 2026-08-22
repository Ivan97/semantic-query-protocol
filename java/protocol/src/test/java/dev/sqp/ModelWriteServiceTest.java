package dev.sqp;

import dev.sqp.control.InMemoryModelStore;
import dev.sqp.control.ModelStore;
import dev.sqp.control.ModelWriteService;
import dev.sqp.validate.ErrorCategory;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.Violation;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 控制面写入语义。
 *
 * <p>这里守的是 ⑤ 阶段唯一的核心主张：
 *
 * <blockquote><b>写入前必过 lint，而且 lint 不过就一个字节都不落盘。</b></blockquote>
 *
 * <p>「校验了」和「校验挡住了写入」是两件事，而且前者<b>看起来</b>就像后者 ——
 * 一个先写后校验的实现，在单元测试里同样会返回一串 violation。
 * 所以这里每一条拒绝之后都要再问一句存储里有没有东西。
 */
class ModelWriteServiceTest {

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static String fixture(String name) throws Exception {
        return Files.readString(conformanceDir().resolve("model." + name + ".json"));
    }

    private static ModelWriteService service(ModelStore store) {
        store.initialize();
        return new ModelWriteService(store);
    }

    private static List<String> codes(List<Violation> vs) {
        return vs.stream().map(Violation::code).toList();
    }

    // ------------------------------------------------------------ lint 先行

    /**
     * lint 不过 → 存储里什么都没有。
     *
     * <p>用的是一个<b>形状合法但语义不成立</b>的模型：分区键指向一个
     * {@code filterable: false} 的字段。JSON Schema 挑不出毛病，
     * 只有 lint 拦得住它 —— 于是这条同时证明了「lint 真的在这条路径上跑了」。
     */
    @Test
    void aModelThatFailsLintIsNotStoredAtAll() {
        ModelStore store = new InMemoryModelStore();
        var r = service(store).create("""
            {"name":"bad","fields":[
              {"name":"city","kind":"dimension","type":"string","filterable":false},
              {"name":"gmv","kind":"measure","type":"decimal"}],
             "physical":{"table":"t","partitionKeys":[{"field":"city","required":true}]}}
            """);

        assertFalse(r.ok());
        assertTrue(codes(r.violations()).contains(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE),
                "期望 lint 拦住不可过滤的必需分区键，实际：" + codes(r.violations()));
        assertTrue(store.list().isEmpty(), "lint 没过，存储里不该留下任何东西");
        assertNull(r.stored());
    }

    /** 一次返回<b>全部</b>问题，不是首条。改一条提交一次的循环在大模型上是折磨。 */
    @Test
    void everyViolationComesBackAtOnceNotJustTheFirst() {
        ModelStore store = new InMemoryModelStore();
        var r = service(store).create("""
            {"name":"Bad Name","fields":[
              {"name":"a","kind":"dimension","type":"string"},
              {"name":"a","kind":"dimension","type":"string"}],
             "grain":["nope"]}
            """);

        assertFalse(r.ok());
        assertTrue(r.violations().size() >= 3,
                "至少该报出名字、重复字段、grain 三处，实际：" + codes(r.violations()));
        assertTrue(codes(r.violations()).contains(ErrorCode.MODEL_NAME_INVALID));
        assertTrue(codes(r.violations()).contains(ErrorCode.MODEL_DUPLICATE_FIELD));
        assertTrue(codes(r.violations()).contains(ErrorCode.MODEL_GRAIN_FIELD_UNKNOWN));
    }

    /**
     * 名字带大写就是不合法的。
     *
     * <p>来历是一次实测：{@code Trade} 在 MySQL 默认排序规则下是 {@code trade}
     * 的重复，在 Postgres 下是另一个模型 —— 同一次写入，一边冲突一边新建，
     * 两边都不报错。见 {@link dev.sqp.meta.ModelName}。
     */
    @Test
    void aNameThatTwoEnginesWouldDisagreeAboutIsRefusedUpFront() {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        for (String bad : new String[]{"Trade", "tràde", "trade ", "1trade", "trade-x", ""}) {
            var r = svc.create("{\"name\":\"" + bad + "\",\"fields\":["
                    + "{\"name\":\"a\",\"kind\":\"dimension\",\"type\":\"string\"}]}");
            assertFalse(r.ok(), "名字 <" + bad + "> 不该被接受");
            assertTrue(codes(r.violations()).contains(ErrorCode.MODEL_NAME_INVALID),
                    "名字 <" + bad + "> 实际报的是 " + codes(r.violations()));
        }
        assertTrue(store.list().isEmpty());
    }

    @Test
    void aDocumentThatIsNotJsonIsAViolationNotACrash() {
        ModelStore store = new InMemoryModelStore();
        var r = service(store).create("{ this is not json");
        assertEquals(List.of(ErrorCode.MODEL_UNPARSEABLE), codes(r.violations()));
        assertTrue(store.list().isEmpty());
    }

    /** 真实 fixture 走一遍 —— 证明这条路径不是只对玩具模型成立。 */
    @Test
    void aRealFixtureRoundTripsThroughTheControlPlane() throws Exception {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        String doc = fixture("hotel_trade_rel");

        var created = svc.create(doc);
        assertTrue(created.ok(), () -> "期望写入成功，实际：" + codes(created.violations()));
        assertEquals("1", created.stored().version());
        assertEquals(doc, svc.get("hotel_trade_rel").orElseThrow().document(),
                "存回来的必须是作者写的那一份，逐字节");
    }

    // ------------------------------------------------------------ 并发与身份

    @Test
    void updateWithoutAVersionIsRefused() throws Exception {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        String doc = fixture("hotel_trade_rel");
        svc.create(doc);

        for (String v : new String[]{null, ""}) {
            var r = svc.update("hotel_trade_rel", doc, v);
            assertEquals(List.of(ErrorCode.MODEL_VERSION_REQUIRED), codes(r.violations()));
        }
        assertEquals("1", svc.get("hotel_trade_rel").orElseThrow().version(),
                "被拒的更新不该动到版本号");
    }

    /**
     * 版本冲突是 {@link ErrorCategory#CONFLICT}，而且<b>可重试</b>。
     *
     * <p>这条如果落进 {@code INVALID_REQUEST}/400，调用方会去检查自己的参数 ——
     * 完全错误的方向。正确的下一步是重读、合并、再写。
     */
    @Test
    void aStaleVersionIsAConflictAndSaysSo() throws Exception {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        String doc = fixture("hotel_trade_rel");
        svc.create(doc);
        svc.update("hotel_trade_rel", doc, "1");

        var r = svc.update("hotel_trade_rel", doc, "1");
        assertFalse(r.ok());
        Violation v = r.violations().get(0);
        assertEquals(ErrorCode.MODEL_VERSION_CONFLICT, v.code());
        assertEquals(ErrorCategory.CONFLICT, v.category());
        assertTrue(v.retryable(), "重读再写是合理的下一步，这条必须是可重试的");
        assertTrue(v.message().contains("version 2"), "冲突要说清当前是几：" + v.message());
    }

    /**
     * 改了名字的文档不能拿去更新别的模型。
     *
     * <p>不拦的话作者以为在改 A，实际清掉了 B —— 只要 B 的版本号碰巧对得上，
     * 而两个都是版本 1 时这相当常见。
     */
    @Test
    void aRenamedDocumentCannotOverwriteADifferentModel() throws Exception {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        String a = fixture("hotel_trade_rel");
        String b = fixture("hotel_visit");
        svc.create(a);
        svc.create(b);

        var r = svc.update("hotel_trade_rel", b, "1");
        assertEquals(List.of(ErrorCode.MODEL_NAME_MISMATCH), codes(r.violations()));
        assertEquals(a, svc.get("hotel_trade_rel").orElseThrow().document(), "A 不该被动过");
        assertEquals(b, svc.get("hotel_visit").orElseThrow().document(), "B 也不该被动过");
        assertEquals("1", svc.get("hotel_visit").orElseThrow().version());
    }

    @Test
    void creatingATakenNameIsReportedAsSuch() throws Exception {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        String doc = fixture("hotel_trade_rel");
        svc.create(doc);

        var r = svc.create(doc);
        assertEquals(List.of(ErrorCode.MODEL_ALREADY_EXISTS), codes(r.violations()));
        assertEquals("1", svc.get("hotel_trade_rel").orElseThrow().version());
    }

    @Test
    void deleteNeedsAVersionAndActuallyRemovesTheModel() throws Exception {
        ModelStore store = new InMemoryModelStore();
        var svc = service(store);
        svc.create(fixture("hotel_trade_rel"));

        assertEquals(List.of(ErrorCode.MODEL_VERSION_REQUIRED),
                codes(svc.delete("hotel_trade_rel", null)));
        assertEquals(List.of(ErrorCode.MODEL_VERSION_CONFLICT),
                codes(svc.delete("hotel_trade_rel", "9")));
        assertTrue(svc.get("hotel_trade_rel").isPresent(), "两次被拒之后模型还得在");

        assertEquals(List.of(), svc.delete("hotel_trade_rel", "1"));
        assertTrue(svc.get("hotel_trade_rel").isEmpty());
        assertEquals(List.of(ErrorCode.MODEL_NOT_FOUND),
                codes(svc.delete("hotel_trade_rel", "1")));
    }

    // ------------------------------------------------------------------ 信封

    /**
     * 「存下了」和「说得出为什么没存下」必须恰好成立一个。
     *
     * <p>两个字段各说各的话是这个仓库付过代价的形状（HANDOFF §6 第十三轮）：
     * 读一个字段的客户端和读另一个的会看到两个不同的故事。
     */
    @Test
    void theResultCannotSayBothOrNeither() {
        assertThrows(IllegalArgumentException.class, () -> new ModelWriteService.Result(
                new dev.sqp.control.StoredModel("t", "{}", "1", java.time.Instant.EPOCH),
                List.of(Violation.of(ErrorCode.MODEL_NAME_INVALID, "name", "x")),
                List.of()));

        assertThrows(IllegalArgumentException.class,
                () -> new ModelWriteService.Result(null, List.of(), List.of()));
    }
}
