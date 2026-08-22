package dev.sqp.control;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link ModelStore} 的内存实现。
 *
 * <p><b>不持久。</b> 进程一停就没了，也不跨进程共享。它不是「第三种存储」，
 * 生产里不要用。
 *
 * <p>它存在有两个理由：
 *
 * <ol>
 *   <li><b>让契约有一个不依赖任何引擎的参照。</b> 一致性用例把同一份清单
 *       同时打在它和两个 JDBC 实现上 —— 如果某条用例只有靠 SQL 才通得过，
 *       那说明那条要求泄漏了实现细节，是契约本身的问题</li>
 *   <li>让参考实现的控制台不必先有一个数据库才跑得起来</li>
 * </ol>
 *
 * <p>它<b>不能替代</b>那两个。文件与内存都没有真正的并发写入，
 * 而乐观并发恰恰是这个契约里最容易各写各的那一部分 ——
 * 只有它绿的话，等于没验。
 */
public final class InMemoryModelStore implements ModelStore {

    private final Map<String, StoredModel> models = new LinkedHashMap<>();
    private final Clock clock;

    public InMemoryModelStore() { this(Clock.systemUTC()); }

    public InMemoryModelStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "InMemoryModelStore.clock");
    }

    @Override public void initialize() { /* 无事可做 —— 但接口要求幂等，这就是幂等 */ }

    @Override public synchronized Optional<StoredModel> get(String name) {
        return Optional.ofNullable(models.get(name));
    }

    @Override public synchronized List<ModelSummary> list() {
        List<ModelSummary> out = new ArrayList<>();
        for (StoredModel m : models.values()) out.add(m.summary());
        out.sort(Comparator.comparing(ModelSummary::name));
        return List.copyOf(out);
    }

    @Override public synchronized StoredModel create(String name, String document) {
        requireInputs(name, document);
        if (models.containsKey(name)) throw new ModelStoreException.AlreadyExists(name);
        StoredModel m = new StoredModel(name, document, "1", now());
        models.put(name, m);
        return m;
    }

    @Override
    public synchronized StoredModel update(String name, String document, String expectedVersion) {
        requireInputs(name, document);
        StoredModel current = require(name, expectedVersion);
        StoredModel next = new StoredModel(
                name, document, Long.toString(Long.parseLong(current.version()) + 1), now());
        models.put(name, next);
        return next;
    }

    @Override public synchronized void delete(String name, String expectedVersion) {
        require(name, expectedVersion);
        models.remove(name);
    }

    /** 与 JDBC 实现一样在到达存储之前拦掉 —— 边界输入不该由每个实现各自发挥。 */
    private static void requireInputs(String name, String document) {
        Objects.requireNonNull(name, "ModelStore: name");
        Objects.requireNonNull(document, "ModelStore: document");
    }

    private StoredModel require(String name, String expectedVersion) {
        StoredModel current = models.get(name);
        if (current == null) throw new ModelStoreException.NotFound(name);
        if (!current.version().equals(expectedVersion)) {
            throw new ModelStoreException.VersionConflict(
                    name, expectedVersion, current.version());
        }
        return current;
    }

    /** 与 JDBC 实现一样截到微秒 —— 精度差异会让同一条用例在两边得到不同结果。 */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
