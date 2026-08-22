package dev.sqp;

import dev.sqp.control.InMemoryModelStore;
import dev.sqp.control.ModelStore;
import dev.sqp.control.ModelSummary;
import dev.sqp.control.ModelWriteService;
import dev.sqp.control.StoredModel;
import dev.sqp.control.StoreModelSource;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.validate.ErrorCode;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 控制面写进去的东西，数据面读得到 —— 而且读到的是<b>一致的一份</b>。
 *
 * <p>在这个类之前，控制面是<b>自洽但未接通</b>的：能写、能校验、能报版本冲突，
 * 而数据面的模型仍然从文件加载，写进去的东西查不到。
 */
class StoreModelSourceTest {

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static String fixture(String name) throws Exception {
        return Files.readString(conformanceDir().resolve("model." + name + ".json"));
    }

    /** 形状合法但 lint 不过：必需分区键指向一个不可过滤的字段。 */
    private static final String UNLOADABLE = """
        {"name":"broken","fields":[
          {"name":"city","kind":"dimension","type":"string","filterable":false},
          {"name":"gmv","kind":"measure","type":"decimal","allowedAggs":["sum"]}],
         "physical":{"table":"t","partitionKeys":[{"field":"city","required":true}]}}
        """;

    // ------------------------------------------------------------------ 用例

    @Test
    void whatTheControlPlaneWritesIsWhatTheDataPlaneSees() throws Exception {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        var write = new ModelWriteService(store);
        var source = new StoreModelSource(store);

        assertEquals(0, source.current().size(), "还没重载，快照是空的");

        write.create(fixture("hotel_trade"));
        assertEquals(0, source.current().size(), "写完还没重载，数据面看不见 —— 这是对的");

        var r = source.reload();
        assertTrue(r.ok(), r.summary());
        assertEquals(1, r.loaded());
        assertTrue(source.current().get("hotel_trade").isPresent());
        assertEquals(Optional.of("1"), source.current().version("hotel_trade"),
                "数据面要说得出它拿的是哪一版");
    }

    @Test
    void anUpdateBumpsTheVersionTheDataPlaneReports() throws Exception {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        var write = new ModelWriteService(store);
        var source = new StoreModelSource(store);

        String doc = fixture("hotel_trade");
        write.create(doc);
        source.reload();
        assertEquals(Optional.of("1"), source.current().version("hotel_trade"));

        write.update("hotel_trade", doc, "1");
        assertEquals(Optional.of("1"), source.current().version("hotel_trade"),
                "重载之前数据面还在用旧的那一版 —— 而它说得出自己在用哪一版");

        source.reload();
        assertEquals(Optional.of("2"), source.current().version("hotel_trade"));
    }

    @Test
    void aDeletedModelLeavesTheSnapshot() throws Exception {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        var write = new ModelWriteService(store);
        var source = new StoreModelSource(store);

        write.create(fixture("hotel_trade"));
        source.reload();
        assertTrue(source.current().get("hotel_trade").isPresent());

        assertEquals(List.of(), write.delete("hotel_trade", "1"));
        source.reload();
        assertTrue(source.current().get("hotel_trade").isEmpty(),
                "删掉的模型不该靠增量重载残留在快照里");
    }

    /**
     * 装不上的模型<b>不进快照</b>，而且被点名。
     *
     * <p>这里绕过了 {@code ModelWriteService}（它会拦住这份文档），直接写进存储 ——
     * 模拟的是真实的三种情况：规则收紧了、模型是更老的协议版本写的、
     * 有人直接改了库。
     */
    @Test
    void anUnloadableModelIsLeftOutAndNamed() throws Exception {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        store.create("hotel_trade", fixture("hotel_trade"));
        store.create("broken", UNLOADABLE);

        var source = new StoreModelSource(store);
        var r = source.reload();

        assertFalse(r.ok());
        assertEquals(1, r.loaded());
        assertEquals(List.of("broken"), List.copyOf(r.rejected().keySet()));
        assertTrue(r.rejected().get("broken").stream()
                        .anyMatch(v -> v.code().equals(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE)),
                "被拒的理由要说清楚：" + r.summary());

        assertTrue(source.current().get("broken").isEmpty(),
                "装不上的模型进了快照，等于假装它能用");
        assertTrue(source.current().get("hotel_trade").isPresent(),
                "一个坏模型不该把别的一起拖下水");
    }

    @Test
    void garbageInTheStoreIsReportedAsUnparseableNotAsACrash() {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        store.create("junk", "{ this is not json");

        var source = new StoreModelSource(store);
        var r = assertDoesNotThrow(source::reload);

        assertFalse(r.ok());
        assertEquals(List.of(ErrorCode.MODEL_UNPARSEABLE),
                r.rejected().get("junk").stream().map(v -> v.code()).toList());
        assertEquals(0, source.current().size());
    }

    /**
     * 存储读不出来时，<b>老快照原地保留</b>。
     *
     * <p>把模型全清掉的话，一次网络抖动就变成一次全站故障 ——
     * 所有查询一起报 {@code MODEL_NOT_FOUND}，而模型其实一个都没变。
     *
     * <p>这与「模型装不上」是两回事：那是「我知道它，而它不能用」，
     * 这是「我不知道现在是什么样」。两种不确定性该有两种处置。
     */
    @Test
    void anUnreachableStoreKeepsTheLastGoodSnapshot() throws Exception {
        var backing = new InMemoryModelStore();
        backing.initialize();
        backing.create("hotel_trade", fixture("hotel_trade"));

        boolean[] broken = {false};
        ModelStore flaky = new ModelStore() {
            @Override public void initialize() { backing.initialize(); }
            @Override public Optional<StoredModel> get(String n) { return backing.get(n); }
            @Override public List<ModelSummary> list() {
                if (broken[0]) throw new IllegalStateException("connection refused");
                return backing.list();
            }
            @Override public StoredModel create(String n, String d) { return backing.create(n, d); }
            @Override public StoredModel update(String n, String d, String v) {
                return backing.update(n, d, v);
            }
            @Override public void delete(String n, String v) { backing.delete(n, v); }
        };

        var source = new StoreModelSource(flaky);
        assertTrue(source.reload().ok());
        ModelRegistry good = source.current();

        broken[0] = true;
        var r = source.reload();

        assertFalse(r.ok());
        assertNotNull(r.storeError());
        assertTrue(r.rejected().isEmpty(), "存储连不上不是「模型有问题」");
        assertSame(good, source.current(),
                "读不到存储就把模型全清掉，等于让一次网络抖动变成一次全站故障");
    }

    /** 换掉的那一下是原子的：拿在手上的旧快照不会被改。 */
    @Test
    void theSwapDoesNotMutateASnapshotSomeoneIsHolding() throws Exception {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        store.create("hotel_trade", fixture("hotel_trade"));

        var source = new StoreModelSource(store);
        source.reload();
        ModelRegistry held = source.current();

        store.create("hotel_visit", fixture("hotel_visit"));
        source.reload();

        assertEquals(1, held.size(), "手上那份不该跟着变");
        assertEquals(2, source.current().size());
        assertTrue(held.get("hotel_visit").isEmpty());
    }

    /** 装配钩子在 lint <b>之前</b>跑 —— 「装不到这个引擎上」正是 lint 要报的。 */
    @Test
    void theAssembleHookRunsBeforeLint() throws Exception {
        ModelStore store = new InMemoryModelStore();
        store.initialize();
        store.create("hotel_trade", fixture("hotel_trade"));

        boolean[] called = {false};
        var source = new StoreModelSource(store, m -> {
            called[0] = true;
            return m;
        });
        assertTrue(source.reload().ok());
        assertTrue(called[0], "装配钩子没被调用");
    }
}
