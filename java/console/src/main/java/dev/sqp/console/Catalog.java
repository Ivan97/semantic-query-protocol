package dev.sqp.console;

import dev.sqp.control.ModelStore;
import dev.sqp.control.ModelWriteService;
import dev.sqp.control.StoreModelSource;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSource;
import dev.sqp.meta.ModelSpec;
import dev.sqp.validate.Violation;
import dev.sqp.sql.Dialect;
import dev.sqp.sql.MaxComputeDialect;
import dev.sqp.sql.MySqlDialect;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.*;
import java.util.stream.Stream;

/**
 * 模型目录。
 *
 * <p>负责三件事：从 {@link ModelStore} 装载模型、按方言装配引擎画像、
 * 以及判定某个模型在当前环境下<b>能不能真的执行</b>。
 *
 * <p>「能不能执行」是探出来的而不是写死的：连不上数据库、或者物理表不存在，
 * 都会让执行按钮该灰掉。写死一张名单，名单和现实迟早会分叉。
 *
 * <h2>模型来自存储，不再来自文件</h2>
 *
 * <p>{@code conformance/} 里的那些文件现在只用来<b>首次播种</b>：存储里没有的
 * 才写进去，而且走的是 {@link ModelWriteService} —— 也就是<b>和别人写模型
 * 走同一条路</b>，同样过 lint。播种走后门的话，控制台里的模型就成了一批
 * 「不受同一套规则约束」的特权模型，而那正是它要演示的东西。
 *
 * <p>这样控制面才真的接通了：{@code POST /api/model-definitions} 写进去、
 * {@link #reload()} 之后，数据面就能查到它 —— 而在此之前，控制面是
 * <b>自洽但未接通</b>的，能写不能用。
 */
final class Catalog {

    private final ModelStore store;
    /** 模型名 → 未装配的原始 spec。用来回答「模型文件自己声明了画像吗」。 */
    private final Map<String, ModelSpec> base = new LinkedHashMap<>();
    /**
     * 方言名 → 该方言下的模型来源。
     *
     * <p><b>每个方言一份</b>，因为引擎画像随方言变，而装配之后才 lint ——
     * 「这个模型装不到这个引擎上」正是 lint 要报的东西之一。
     */
    private final Map<String, StoreModelSource> byDialect = new LinkedHashMap<>();
    /** 模型名 → 方言名 → 装不上去的原因。空即处处装得上。 */
    private final Map<String, Map<String, String>> unloadable = new LinkedHashMap<>();
    private final Map<String, Boolean> executable = new LinkedHashMap<>();

    private final String jdbcUrl;
    private final String jdbcUser;
    private final String jdbcPassword;

    Catalog(ModelStore store, Path conformanceDir,
            String jdbcUrl, String jdbcUser, String jdbcPassword) throws Exception {
        this.store = store;
        this.jdbcUrl = jdbcUrl;
        this.jdbcUser = jdbcUser;
        this.jdbcPassword = jdbcPassword;
        store.initialize();
        seed(conformanceDir);

        for (String family : dialectNames()) {
            Dialect d = dialect(family);
            byDialect.put(family, new StoreModelSource(store, m -> withEngine(m, d)));
        }
        reload();
    }

    /**
     * 首次播种：存储里没有的模型才从 {@code conformance/} 写进去。
     *
     * <p><b>走 {@link ModelWriteService}，不是直接塞进存储</b> ——
     * 和别人写模型走同一条路，同样过 lint。走后门的话，控制台里的模型就成了
     * 一批不受同一套规则约束的特权模型。
     *
     * <p>已经存在的<b>不覆盖</b>：你在控制台里改过的模型，重启不该被文件盖回去。
     */
    private void seed(Path conformanceDir) throws Exception {
        var write = new ModelWriteService(store);
        try (Stream<Path> files = Files.list(conformanceDir)) {
            List<Path> models = files
                    .filter(p -> p.getFileName().toString().startsWith("model."))
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
            for (Path p : models) {
                ModelSpec m = ModelSpecReader.fromPath(p);
                base.put(m.name(), m);
                if (store.get(m.name()).isPresent()) continue;
                var r = write.create(Files.readString(p));
                if (!r.ok()) {
                    System.err.println("[catalog] 播种 " + m.name() + " 被拒："
                            + r.violations());
                }
            }
        }
    }

    /**
     * 重新从存储读一遍全部模型。
     *
     * <p>控制面写完之后要调它 —— 否则写进去的东西数据面看不见。
     * 什么时候调是<b>部署策略</b>，所以由调用方决定，不在 {@code StoreModelSource} 里。
     */
    void reload() {
        unloadable.clear();
        for (String family : dialectNames()) {
            var r = byDialect.get(family).reload();
            r.rejected().forEach((name, vs) -> {
                List<String> keys = new ArrayList<>();
                for (Violation v : vs) keys.add(v.code() + " @ " + v.target());
                unloadable.computeIfAbsent(name, k -> new LinkedHashMap<>())
                          .put(family, String.join("; ", keys));
                System.err.println("[catalog] " + name + " 装不到 " + family
                        + " 上：" + keys + "（这是逐方言绑定的代价，不是故障）");
            });
            if (r.storeError() != null) {
                System.err.println("[catalog] " + family + " " + r.summary());
            }
        }
        probeExecutability();
    }

    static List<String> dialectNames() {
        return List.of("mysql", "maxcompute");
    }

    static Dialect dialect(String family) {
        return switch (family) {
            case "mysql" -> new MySqlDialect();
            case "maxcompute" -> new MaxComputeDialect();
            default -> throw new IllegalArgumentException("未知方言: " + family);
        };
    }

    /**
     * 装配引擎画像。
     *
     * <p>模型自己声明了 engine 就不覆盖 —— {@code hotel_trade_mc} 是
     * MaxCompute 模型，把 MySQL 的画像盖上去会让它凭空获得
     * {@code caseInsensitiveMatch}，而那是它真的不支持的能力。
     */
    private static ModelSpec withEngine(ModelSpec m, Dialect d) {
        if (m.hasEngine()) return m;
        return new ModelSpec(m.name(), m.displayName(), m.fields(), m.operators(),
                m.limits(), m.rowFilter(), d.engineSpec(), m.weekStart(), m.physical(),
                m.grain(), m.comparePolicy());
    }

    /**
     * 该方言的模型来源。
     *
     * <p><b>给出的是 {@link ModelSource} 而不是当下那份 {@link ModelRegistry}</b>：
     * 交出一份快照的话，拿着它的服务就永远停在那一刻 ——
     * 重载之后它照旧用旧模型，而且说不出自己在用旧的。
     */
    ModelSource source(String dialectFamily) {
        StoreModelSource s = byDialect.get(dialectFamily);
        if (s == null) throw new IllegalArgumentException("未知方言: " + dialectFamily);
        return s;
    }

    ModelRegistry registry(String dialectFamily) {
        return source(dialectFamily).current();
    }

    Collection<ModelSpec> models(String dialectFamily) {
        return registry(dialectFamily).all();
    }

    Optional<ModelSpec> model(String dialectFamily, String name) {
        return registry(dialectFamily).get(name);
    }

    /**
     * 模型文件<b>自己</b>声明了引擎画像吗。
     *
     * <p>要区分「模型声明的」与「控制台注入的」：`hotel_trade` 与
     * `hotel_trade_part` 都没有 engine 块，这是刻意的 —— 用来演示
     * 「无画像 ⇒ 能力检查整体关闭」。控制台为了能生成 SQL 给它们注入了画像，
     * 如果不把这件事说出来，那个真实行为就再也演示不出来了。
     */
    boolean engineDeclared(String modelName) {
        ModelSpec m = base.get(modelName);
        return m != null && m.hasEngine();
    }

    /** 默认方言：模型声明了引擎就用它声明的，否则按 MySQL 走（本地能真跑的那个）。 */
    String defaultDialect(String modelName) {
        ModelSpec m = base.get(modelName);
        if (m != null && m.hasEngine() && m.engine().family() != null) {
            return m.engine().family();
        }
        return "mysql";
    }

    /**
     * 这个模型在哪些方言上装不上去，以及为什么。
     *
     * <p>把它交给前端不是可有可无的：逃生口（{@code expr.bindings}）的代价就是
     * 「这个模型绑死在某几个引擎上」，而代价看不见的话，人就会当它没有代价。
     */
    Map<String, String> unloadableOn(String modelName) {
        return unloadable.getOrDefault(modelName, Map.of());
    }

    boolean isExecutable(String modelName) {
        return executable.getOrDefault(modelName, false);
    }

    boolean databaseAvailable() {
        return executable.containsValue(true);
    }

    String jdbcUrl() { return jdbcUrl; }
    String jdbcUser() { return jdbcUser; }
    String jdbcPassword() { return jdbcPassword; }

    /**
     * 探测每个模型背后的物理表在不在。
     *
     * <p>只在启动时做一次。连不上就全部标为不可执行 —— 前端据此禁用「执行」，
     * 但校验、SQL 预览、AST 仍然可用，它们本来就不需要数据库。
     */
    private void probeExecutability() {
        for (ModelSpec m : base.values()) executable.put(m.name(), false);

        try (Connection conn = DriverManager.getConnection(jdbcUrl, jdbcUser, jdbcPassword)) {
            for (ModelSpec m : base.values()) {
                // MaxCompute 模型不指望能在 MySQL 上跑
                if (m.hasEngine() && !"mysql".equals(m.engine().family())) continue;
                String table = m.physical() != null && m.physical().table() != null
                        ? m.physical().table() : m.name();
                executable.put(m.name(), tableExists(conn, table));
            }
        } catch (Exception e) {
            System.err.println("[catalog] 数据库不可用，执行能力关闭: " + e.getMessage());
        }
    }

    /**
     * 表名来自模型文件而不是请求，因此可以直接进 SQL 文本。
     *
     * <p>这一点值得说明：整个仓库的注入免疫依赖「<b>请求来的值</b>绝不进入
     * SQL 文本」，而这里的表名不是请求来的，是模型声明的一部分 —— 它和列名同源。
     * 真正危险的是把请求里的字符串拼进来，那种事这里一件也没有。
     *
     * <p>请求里确实会进入 SQL 文本的只有输出别名一处，它走
     * {@code Dialect.quote} 的引号翻倍，与这条路径无关。
     */
    private static boolean tableExists(Connection conn, String table) {
        try (Statement st = conn.createStatement()) {
            st.executeQuery("SELECT 1 FROM " + table + " LIMIT 1").close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
