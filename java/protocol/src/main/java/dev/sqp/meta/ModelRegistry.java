package dev.sqp.meta;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 模型注册表 —— 一份<b>不可变的快照</b>。
 *
 * <h2>为什么必须不可变</h2>
 *
 * <p>它以前是个可变的 {@code LinkedHashMap}，{@code register()} 原地改。
 * 只要模型是启动时从文件加载一次，这没问题。接上
 * {@link dev.sqp.control.ModelStore}（会重载）之后，问题立刻是<b>可达</b>的：
 *
 * <p>一次 {@code submit} 里，校验读一次注册表、取模型去执行又读一次。
 * 中间要是被重载改掉，这条查询就是<b>按 A 校验、按 B 执行</b>的 ——
 * 校验说「这个字段可过滤」，执行时那个字段已经换了物理列。
 * SQL 合法、执行成功、结果不对，而且没有任何东西会报错。
 *
 * <p>修法是两层，缺一不可：
 * <ol>
 *   <li>注册表本身不可变 —— 拿到手的那一份不会在脚下变</li>
 *   <li>一次请求<b>只取一次</b>快照，见 {@link ModelSource}</li>
 * </ol>
 *
 * <p>只做第一层是不够的：每次都从 {@code ModelSource} 现取一份不可变快照，
 * 两次取到的仍然可以是不同的两份。
 *
 * <h2>{@code with} 而不是 {@code register}</h2>
 *
 * <p>改名是刻意的。{@code register} 听起来像「往里加一个」，而它现在<b>返回新的一份</b>。
 * 沿用旧名字的话，这种写法读起来完全正常而实际上什么都没做：
 *
 * <pre>{@code
 * ModelRegistry reg = new ModelRegistry();
 * for (ModelSpec m : models) reg.register(m);   // 返回值被丢掉，reg 永远是空的
 * }</pre>
 *
 * <p><b>改名并不能让它编译不过</b> —— Java 允许丢弃返回值，改叫 {@code with}
 * 之后 {@code reg.with(m);} 照样编译得过、照样什么都没做。改名换来的只是
 * <b>读的时候看得出不对</b>：{@code with} 明摆着是个「返回新值」的名字，
 * 一个不接返回值的 {@code with} 一眼就可疑，而 {@code register} 不会。
 *
 * <p>真正拦住它的是用例：注册表空了，查询就报 {@code MODEL_NOT_FOUND}，
 * 一致性用例整片变红。这次改造里那五处循环正是这样被抓出来的。
 */
public final class ModelRegistry {

    /** 一个模型，连同它来自哪一版。 */
    private record Entry(ModelSpec spec, String version) {}

    private final Map<String, Entry> models;

    public ModelRegistry() { this(Map.of()); }

    private ModelRegistry(Map<String, Entry> models) {
        this.models = models;
    }

    /** 从一批模型建一份快照。没有版本 —— 从文件加载的模型本来就没有。 */
    public static ModelRegistry of(Collection<ModelSpec> specs) {
        ModelRegistry r = new ModelRegistry();
        for (ModelSpec s : specs) r = r.with(s);
        return r;
    }

    /** @return <b>新的一份</b>，原来那份一个字节不动 */
    public ModelRegistry with(ModelSpec spec) {
        return with(spec, null);
    }

    /**
     * 带上版本 —— 模型是从 {@link dev.sqp.control.ModelStore} 读来的时候。
     *
     * @param version 控制面给的版本号；从文件加载时传 null
     */
    public ModelRegistry with(ModelSpec spec, String version) {
        Objects.requireNonNull(spec, "ModelRegistry.with(spec)");
        Map<String, Entry> next = new LinkedHashMap<>(models);
        next.put(spec.name(), new Entry(spec, version));
        return new ModelRegistry(Map.copyOf(next));
    }

    public Optional<ModelSpec> get(String name) {
        Entry e = models.get(name);
        return e == null ? Optional.empty() : Optional.of(e.spec());
    }

    /**
     * 这个模型来自哪一版。
     *
     * <p><b>可以为空，而且空必须看得见。</b> 从文件加载的模型没有版本 ——
     * 那时缓存<b>没法安全地按模型版本分键</b>，而调用方需要知道这件事。
     *
     * <p>编一个（"1"、""、时间戳）会让缓存以为自己是安全的 ——
     * 与 {@code bytesScanned} 恒为 0 是同一类谎：一个看着像答案的非答案，
     * 比一个明说「不知道」危险得多。
     */
    public Optional<String> version(String name) {
        Entry e = models.get(name);
        return e == null ? Optional.empty() : Optional.ofNullable(e.version());
    }

    /** 按加入顺序。 */
    public List<ModelSpec> all() {
        return models.values().stream().map(Entry::spec).toList();
    }

    public int size() { return models.size(); }
}
