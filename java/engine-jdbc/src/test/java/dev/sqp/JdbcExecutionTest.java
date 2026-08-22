package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sqp.api.Column;
import dev.sqp.api.ColumnSchema;
import dev.sqp.api.QueryResponse;
import dev.sqp.api.SubmitRequest;
import dev.sqp.api.ValidatingQueryService;
import dev.sqp.jdbc.JdbcExecutor;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.CompareOp;
import dev.sqp.model.Literal;
import dev.sqp.model.Predicate;
import dev.sqp.model.Query;
import dev.sqp.sql.Dialect;
import dev.sqp.sql.SqlBuilder;
import dev.sqp.sql.MaxComputeDialect;
import dev.sqp.sql.MySqlDialect;
import dev.sqp.sql.PostgresDialect;
import dev.sqp.sql.SqlStatement;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 执行一致性：Dialect 生成的 SQL 交给真实 MySQL 跑，断言<b>结果集</b>。
 *
 * <p>在这组测试之前，SQL 生成只被字符串断言覆盖过。字符串断言能证明
 * 「生成的字符串长这样」，证明不了三件事：
 * <ol>
 *   <li>这串 SQL 引擎能不能解析</li>
 *   <li>解析了算得对不对</li>
 *   <li>那些声明为 {@code emulated} 的能力，模拟得是否语义等价</li>
 * </ol>
 *
 * <p>期望值全部可手算复核，见 {@code docker/mysql/init/02-seed.sql} 顶部的对照表。
 * 期望值<b>不是跑一遍实现拿到的</b> —— 那样测的只是「实现和自己一致」。
 *
 * <p>数据库不可用时整组跳过而不是失败：这组测试需要
 * {@code docker compose -f docker/compose.yaml up -d}，
 * 不该让没起容器的人以为代码坏了。
 */
class JdbcExecutionTest {

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * 连接串必须显式声明字符集。
     *
     * <p>不声明时中文过滤会<b>静默匹配不到</b>：谓词合法、SQL 合法、执行成功、
     * 返回空集。这是连接配置层面的同一类失败 —— 与协议里反复强调的那类一样，
     * 失败是无声的。
     */
    private static final String URL = env("SQP_MYSQL_URL",
            "jdbc:mysql://127.0.0.1:13306/sqp"
            + "?characterEncoding=UTF-8&connectionCollation=utf8mb4_0900_ai_ci");
    private static final String USER = env("SQP_MYSQL_USER", "root");
    private static final String PASSWORD = env("SQP_MYSQL_PASSWORD", "sqp");

    /**
     * 一个可执行引擎。
     *
     * <p>两个可执行引擎的价值是<b>它们会大声地互相打脸</b>：同一条查询算出
     * 不同结果，翻译 bug 立刻暴露。单引擎测试看不见这一类 ——
     * 而方言层的全部价值主张恰恰是「翻译得对」。
     */
    private record Engine(String family, String url, String user, String password) {}

    /**
     * Postgres 连接串里的 {@code stringtype=unspecified} 不是可选项。
     *
     * <p>SqlBuilder 把 {@code Literal.Date} 绑成字符串（分区键那条路径要求它
     * 保持字符串形态）。pgjdbc 默认把 String 当 varchar 送，打在 date 列上
     * 会直接类型不匹配报错。设成 unspecified 让 Postgres 自己推断类型。
     */
    private static final List<Engine> ENGINES = List.of(
            new Engine("mysql", URL, USER, PASSWORD),
            new Engine("postgres",
                    env("SQP_POSTGRES_URL",
                            "jdbc:postgresql://127.0.0.1:15432/sqp?stringtype=unspecified"),
                    env("SQP_POSTGRES_USER", "sqp"),
                    env("SQP_POSTGRES_PASSWORD", "sqp")));

    private static Engine engine(String family) {
        return ENGINES.stream().filter(e -> e.family().equals(family)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("没有可执行的引擎: " + family));
    }

    private static String env(String k, String fallback) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    /** 探活。连不上就跳过，并把原因说清楚 —— 不是让没起容器的人以为代码坏了。 */
    private static String unavailableReason(Engine e) {
        try (Connection c = DriverManager.getConnection(e.url(), e.user(), e.password())) {
            return c.isValid(3) ? null : "连接无效";
        } catch (Exception ex) {
            return ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
    }

    private static String unavailableReason() {
        return unavailableReason(engine("mysql"));
    }

    private static Dialect dialectOf(String family) {
        return switch (family) {
            case "mysql" -> new MySqlDialect();
            case "maxcompute" -> new MaxComputeDialect();
            case "postgres" -> new PostgresDialect();
            default -> throw new IllegalArgumentException("未知方言: " + family);
        };
    }

    /**
     * 用方言自己给出的引擎画像装配模型。
     *
     * <p>画像不是手写 JSON，而是从 Dialect 冒泡上来的 ——
     * 声明的能力与实际能生成的 SQL 由同一份代码负责，不会漂移。
     */
    private static ModelSpec modelFor(String name, Dialect d) throws Exception {
        ModelSpec base = ModelSpecReader.fromPath(
                conformanceDir().resolve("model." + name + ".json"));
        return new ModelSpec(base.name(), base.displayName(), base.fields(), base.operators(),
                base.limits(), null, d.engineSpec(), base.weekStart(), base.physical(),
                base.grain(), base.comparePolicy());
    }

    @TestFactory
    List<DynamicTest> executionCases() throws Exception {
        JsonNode root = M.readTree(conformanceDir().resolve("execution-cases.json").toFile());
        JsonNode fileContext = root.get("context");

        Map<String, String> skip = new LinkedHashMap<>();
        for (Engine e : ENGINES) skip.put(e.family(), unavailableReason(e));

        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            String name = c.get("name").asText();
            for (String family : dialectsOf(c)) {
                Engine e = engine(family);
                tests.add(DynamicTest.dynamicTest(name + " @" + family, () -> {
                    String reason = skip.get(family);
                    if (reason != null) {
                        org.junit.jupiter.api.Assumptions.abort(
                                family + " 不可用（" + reason + "）。先跑 "
                                + "docker compose -f docker/compose.yaml up -d --wait");
                    }
                    runCase(c, fileContext, e);
                }));
            }
        }
        return tests;
    }

    /**
     * 这条用例要在哪些引擎上跑。
     *
     * <p>缺省沿用旧的 {@code dialect} 单数字段 —— 有些用例是方言专属的
     * （比如 MaxCompute 的分区形态），强行跑到别的引擎上没有意义。
     * 但<b>能跑两边的就该跑两边</b>：单引擎绿只证明「和自己一致」。
     */
    private static List<String> dialectsOf(JsonNode c) {
        if (c.has("dialects")) {
            List<String> out = new ArrayList<>();
            for (JsonNode d : c.get("dialects")) out.add(d.asText());
            return out;
        }
        return List.of(c.get("dialect").asText());
    }

    /**
     * 取该引擎的期望值。
     *
     * <p>{@code expectBy.<engine>} 覆盖 {@code expect} 的同名键。
     * <b>每出现一次覆盖，就是一处已记录的引擎差异</b> ——
     * 这份清单本身就是产出，所以覆盖应当罕见且必须写明理由。
     */
    private static JsonNode expectFor(JsonNode c, String family) {
        JsonNode base = c.get("expect");
        JsonNode by = c.path("expectBy").path(family);
        if (by.isMissingNode() || by.isNull()) return base;
        ObjectNode merged = (ObjectNode) base.deepCopy();
        by.fields().forEachRemaining(f -> merged.set(f.getKey(), f.getValue()));
        return merged;
    }

    private void runCase(JsonNode c, JsonNode fileContext, Engine e) throws Exception {
        String name = c.get("name").asText() + " @" + e.family();
        Dialect dialect = dialectOf(e.family());
        ModelSpec model = modelFor(c.get("model").asText(), dialect);

        // context 在文件级统一给出 —— 每条用例重复三行 tenant/actor/purpose 没有信息量
        ObjectNode queryJson = (ObjectNode) c.get("query").deepCopy();
        queryJson.set("context", fileContext.deepCopy());

        ValidationResult vr = new QueryValidator(new ModelRegistry().with(model))
                .validate(queryJson);
        assertTrue(vr.valid(), () -> name + " 的查询没通过校验（用例本身写错了）: " + vr.violations());
        Query query = vr.query();

        JdbcExecutor executor = JdbcExecutor.forUrl(e.url(), e.user(), e.password(), dialect);
        SqlStatement stmt = executor.toSql(query, model);

        QueryResponse resp = executor.execute(query, model, "test_" + name);

        // 逐条 dump —— 这个仓库历史上每一批都是把两边输出 diff 出来验的，
        // 只看「绿了」不足以说明问题
        System.out.println("========== " + name + " ==========");
        System.out.println(stmt.display());
        System.out.println("  params: " + stmt.parameters());

        assertTrue(resp.succeeded(),
                () -> name + " 执行失败: " + resp.errorOpt().map(Object::toString).orElse("?"));

        JsonNode expect = expectFor(c, e.family());
        assertSchema(name, expect.get("schema"), resp.result().schema());

        List<List<String>> actual = transpose(resp.result().columns());
        System.out.println("  rows: " + actual);
        assertRows(name, expect.get("rows"), actual);
    }

    /**
     * 没写 page 的查询不会变成无界扫描，而且截断这件事必须<b>说出来</b>。
     *
     * <p>`page` 在协议里可选，不写时生成的 SQL 里没有 LIMIT 子句。执行器用
     * 模型声明的 {@code limits.maxSize} 兜底 —— 但兜底之后如果闷声返回，
     * 调用方会以为拿到的是全部结果，那就成了本仓库最在意的那种静默失败。
     *
     * <p>截断原因是 {@code policyLimit} 而不是 {@code requestLimit}，
     * 且<b>不给游标</b>：那不是分页走到了下一页，是策略把结果削掉了。
     */
    @org.junit.jupiter.api.Test
    void missingPageIsCappedByModelMaxSizeAndSaysSo() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                "MySQL 不可用，跳过");

        Dialect dialect = new MySqlDialect();
        ModelSpec base = modelFor("hotel_trade", dialect);
        // 把上限压到 2，而 city 分组有 3 组 —— 这样才撞得上
        ModelSpec capped = new ModelSpec(base.name(), base.displayName(), base.fields(),
                base.operators(), new dev.sqp.meta.Limits(2, 100000, 120000, 500000000000L),
                null, base.engine(), base.weekStart(), base.physical(), base.grain(), base.comparePolicy());

        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "city" },
                          { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "context": { "tenant": "fliggy", "actor": "console", "purpose": "cap-test" } }
            """;
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(capped))
                .validate(M.readTree(json));
        assertTrue(vr.valid(), () -> "用例本身没通过校验: " + vr.violations());

        JdbcExecutor executor = JdbcExecutor.forUrl(URL, USER, PASSWORD, dialect);
        SqlStatement stmt = executor.toSql(vr.query(), capped);
        assertFalse(stmt.sql().contains("LIMIT"), "没写 page，SQL 里本就不该有 LIMIT:\n" + stmt.sql());

        QueryResponse resp = executor.execute(vr.query(), capped, "test_cap");
        assertTrue(resp.succeeded(), () -> String.valueOf(resp.errorOpt().orElse(null)));

        assertEquals(2, resp.stats().rowCount(), "应当被 maxSize 截到 2 行");
        assertTrue(resp.stats().truncated(), "截断了就必须说出来");
        assertEquals(dev.sqp.api.TruncatedBy.POLICY_LIMIT, resp.stats().truncatedBy(),
                "是策略上限削的，不是请求自己设的 limit");
        assertNull(resp.stats().nextCursor(),
                "策略截断不该给游标 —— 那会诱导调用方以为还能翻出剩下的");
    }

    /**
     * 同一度量两种聚合、且没有同名输出列时，必须<b>报错而不是挑一个</b>。
     *
     * <p>「均值 ≥ 1500」和「总和 ≥ 1500」是两个不同的问题。挑一个是在替调用方
     * 做决定，挑错的代价是一份看着完全正常的错结果 —— 没有异常、没有告警，
     * 只是行数不对。
     *
     * <p>错误类别必须是 {@code INVALID_REQUEST} 而不是 {@code INTERNAL}：
     * 是这个查询说不清楚，不是服务端坏了。报 INTERNAL 会让调用方去重试，
     * 而重试一万次还是同样的输入。
     */
    /**
     * Postgres 把标识符<b>静默</b>截到 63 字节，MySQL 不截。
     *
     * <p>这条用例钉的是这个差异的<b>边界在哪</b> —— 它比看上去的小：
     *
     * <ul>
     *   <li>单个长别名：两边结果完全相同。执行器按下标读列
     *       （{@code rs.getString(c + 1)}），列名取的是<b>请求里写的那个</b>
     *       而不是库返回的，所以截断漏不进协议的契约。
     *       正例见 {@code execution-cases.json} 的
     *       {@code alias/long-alias-is-unaffected-by-postgres-truncation}。</li>
     *   <li>两个别名在<b>前 63 字节相同</b>：协议的 {@code DUPLICATE_ALIAS}
     *       比的是精确字符串，放行；而 Postgres 把它们截成同一个名字。
     *       不带 ORDER BY 时结果仍然对（按下标读），
     *       <b>一旦 ORDER BY 引用其中一个就会撞上 {@code is ambiguous}</b>。</li>
     * </ul>
     *
     * <p>所以结论是：这是一个<b>响亮</b>的失败，不是静默的错结果 ——
     * 这也是本仓库没有为此加一条别名长度限制的理由。加了就等于替 MySQL 用户
     * 发明一条引擎并不施加的限制，而收益只是把一个已经会报错的情形提前报错。
     * 真要做，它属于引擎画像（方言四分法 ②）而不是协议层的硬编码。
     */
    /**
     * <b>模型声明的 grain 必须真的唯一 —— 拿两个引擎去问数据。</b>
     *
     * <p>{@code ModelLinter} 只能查结构：字段存在、是维度、不重复。
     * 它查不出 {@code grain: ["city"]} 这种<b>写法完全合法而内容完全错</b>的声明，
     * 而粒度是后面一整串推导的地基 —— 关系的 cardinality、预聚合表能不能用、
     * {@code countDistinct} 数的是什么，全挂在它上面。
     * <b>声明错的粒度比没有粒度更危险</b>：它会让那些推导一起错，而且错得静默。
     *
     * <p>本仓库为「声明了没人执行」付过太多次代价（见 HANDOFF §6 第五到第十五轮），
     * 所以 grain 这个<b>新增的声明</b>必须同时带上<b>新增的验证</b>。
     *
     * <p>判据写成 {@code GROUP BY grain HAVING COUNT(*) > 1} 必须为空，
     * 而不是 {@code COUNT(*) = COUNT(DISTINCT ...)}：后者的多列写法是方言差异
     * （MySQL {@code COUNT(DISTINCT a,b)}、Postgres 要行构造器），
     * 前者两个引擎逐字相同，而且失败时能<b>指出是哪几行</b>撞了。
     */
    @org.junit.jupiter.api.Test
    void declaredGrainIsActuallyUniqueInBothEngines() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                "引擎不可用，跳过");

        int checked = 0;
        for (Engine e : ENGINES) {
            Dialect dialect = dialectOf(e.family());
            for (String name : List.of("hotel_trade", "hotel_visit")) {
                ModelSpec model = modelFor(name, dialect);
                assertTrue(model.hasGrain(), name + " 应当声明 grain");

                List<String> cols = new ArrayList<>();
                for (String field : model.grain()) {
                    cols.add(new SqlBuilder(dialect).columnExpr(model, field));
                }
                String keys = String.join(", ", cols);
                String table = model.physical() == null || model.physical().table().isEmpty()
                        ? dialect.quote(model.name())
                        : model.physical().table();
                String sql = "SELECT " + keys + ", COUNT(*) AS n FROM " + table
                        + " GROUP BY " + keys + " HAVING COUNT(*) > 1";

                try (Connection conn = java.sql.DriverManager.getConnection(
                             e.url(), e.user(), e.password());
                     PreparedStatement ps = conn.prepareStatement(sql);
                     ResultSet rs = ps.executeQuery()) {
                    List<String> dupes = new ArrayList<>();
                    while (rs.next()) {
                        dupes.add(rs.getString(1) + " ×" + rs.getLong(cols.size() + 1));
                    }
                    assertTrue(dupes.isEmpty(), () ->
                            name + " 在 " + e.family() + " 上声明的 grain " + model.grain()
                            + " 不唯一 —— 撞了这些: " + dupes + "\n  " + sql);
                }
                checked++;
            }
        }
        assertEquals(4, checked, "两个模型 × 两个引擎");
    }

    /**
     * 真跑一条查询，看信封里的成本数字诚不诚实。
     *
     * <p>JDBC 这条路上没有任何东西量得出扫了多少字节 —— 那就<b>说不知道</b>。
     * 上面那些 SDK 用例证明的是「{@code QueryStats} 装得下不知道」，
     * 这一条证明的是「执行器真的这么报」。两件事，前者不蕴含后者。
     *
     * <p>{@code elapsedMs} 反过来：它是实测的，所以必须是个真数。
     */
    @org.junit.jupiter.api.Test
    void executionReportsAnUnknownByteCountNotZero() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                "引擎不可用，跳过");

        for (Engine e : ENGINES) {
            Dialect dialect = dialectOf(e.family());
            ModelSpec model = modelFor("hotel_trade", dialect);
            String json = """
                { "model": "hotel_trade",
                  "select": [ { "kind": "dimension", "field": "city", "as": "city" },
                              { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
                  "page": { "limit": 10 },
                  "context": { "tenant": "t", "actor": "a", "purpose": "cost" } }
                """;
            ValidationResult vr = new QueryValidator(new ModelRegistry().with(model))
                    .validate(M.readTree(json));
            assertTrue(vr.valid(), () -> "用例本身没通过校验: " + vr.violations());

            QueryResponse resp = JdbcExecutor.forUrl(e.url(), e.user(), e.password(), dialect)
                    .execute(vr.query(), model, "test_cost_" + e.family());

            assertTrue(resp.succeeded(), () -> e.family() + " 执行失败: " + resp.errorOpt());
            assertNull(resp.stats().bytesScanned(),
                    e.family() + " 没量过字节数，就该说不知道而不是报 0");
            assertTrue(resp.stats().elapsedMs() >= 0, "耗时是实测的");
            assertEquals(3, resp.stats().rowCount());
        }
    }

    @org.junit.jupiter.api.Test
    void longAliasCollisionOnPostgresFailsLoudlyRatherThanSilently() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                "引擎不可用，跳过");

        Dialect dialect = dialectOf("postgres");
        Engine pg = engine("postgres");
        ModelSpec model = modelFor("hotel_trade", dialect);

        // 前 63 字节完全相同，只在第 64 位不同 —— 协议认为它们不重复
        String prefix = "a".repeat(63);
        String template = """
            { "model": "hotel_trade",
              "select": [
                { "kind": "measure", "measure": "gmv", "agg": "sum", "as": "%s1" },
                { "kind": "measure", "measure": "gmv", "agg": "max", "as": "%s2" } ],
              %s
              "page": { "limit": 10 },
              "context": { "tenant": "t", "actor": "a", "purpose": "truncation" } }
            """;

        // ① 不带 ORDER BY：协议放行，Postgres 截成两个同名列，
        //    但按下标读所以值仍然是对的 —— 契约没有被破坏
        String plain = template.formatted(prefix, prefix, "");
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree(plain));
        assertTrue(vr.valid(),
                () -> "协议只比精确字符串，这两个别名不算重复: " + vr.violations());

        JdbcExecutor executor = JdbcExecutor.forUrl(pg.url(), pg.user(), pg.password(), dialect);
        QueryResponse ok = executor.execute(vr.query(), model, "test_trunc_plain");
        assertTrue(ok.succeeded(), () -> "不带 ORDER BY 时应当正常返回: " + ok.errorOpt());

        List<List<String>> rows = transpose(ok.result().columns());
        assertEquals(List.of(List.of("7500.00", "1200.00")), rows,
                "截断不该影响取值 —— 执行器是按下标读的");
        // 列名报的是【请求里写的那个】，两列各不相同，尽管库里它们已经同名了
        assertEquals(prefix + "1", ok.result().schema().get(0).name());
        assertEquals(prefix + "2", ok.result().schema().get(1).name());

        // ② 带 ORDER BY：截断之后两列同名，引用就说不清了。
        //    要点是它【报错】而不是悄悄挑一列
        String ordered = template.formatted(prefix, prefix,
                "\"orderBy\": [{ \"ref\": \"" + prefix + "1\", \"direction\": \"desc\" }],");
        ValidationResult vr2 = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree(ordered));
        assertTrue(vr2.valid(), () -> "用例本身没通过校验: " + vr2.violations());

        QueryResponse bad = executor.execute(vr2.query(), model, "test_trunc_ordered");
        assertFalse(bad.succeeded(), "两列被截成同名之后，ORDER BY 不该悄悄挑一个");
        assertTrue(bad.errorOpt().orElseThrow().message().contains("ambiguous"),
                () -> "期望 Postgres 说它 ambiguous: " + bad.errorOpt());
    }

    @org.junit.jupiter.api.Test
    void ambiguousMeasureReferenceIsRefusedLoudly() throws Exception {
        Dialect dialect = new MySqlDialect();
        ModelSpec model = modelFor("hotel_trade", dialect);

        String json = """
            { "model": "hotel_trade",
              "select": [
                { "kind": "dimension", "field": "city", "as": "city" },
                { "kind": "measure", "measure": "gmv", "agg": "sum", "as": "gmv_sum" },
                { "kind": "measure", "measure": "gmv", "agg": "avg", "as": "gmv_avg" } ],
              "where": { "type": "gte", "field": "gmv", "value": { "t": "decimal", "v": "1500" } },
              "page": { "limit": 10 },
              "context": { "tenant": "t", "actor": "a", "purpose": "ambiguity" } }
            """;
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree(json));
        assertTrue(vr.valid(), () -> "用例本身没通过校验: " + vr.violations());

        JdbcExecutor executor = JdbcExecutor.forUrl(URL, USER, PASSWORD, dialect);
        QueryResponse resp = executor.execute(vr.query(), model, "test_ambiguous");

        assertFalse(resp.succeeded(), "说不清的引用不该悄悄挑一个跑出结果");
        dev.sqp.api.SqpError err = resp.errorOpt().orElseThrow();
        assertEquals(dev.sqp.validate.ErrorCategory.INVALID_REQUEST, err.category(),
                "是查询说不清楚，不是服务端坏了: " + err);
        assertFalse(err.retryable(), "重试一万次还是同样的输入");
    }

    /**
     * 模型声明的行级安全与主体级的<b>都要生效，不是二选一</b>。
     *
     * <p>早先写成三元表达式：模型上只要声明了任意 rowFilter，
     * RowFilterProvider 就再也不会被调用。于是某天有人给模型加一条
     * 「排除测试数据」的过滤，该模型的租户隔离就静默消失了。
     *
     * <p>这条用 3700 / 5800 两个数把它分开：只生效模型那条时是 5800
     * （全部非 bronze 行），两条都生效才是 3700（亚朵的四行）。
     */
    @org.junit.jupiter.api.Test
    void modelRowFilterAndActorRowFilterAreBothApplied() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                "MySQL 不可用，跳过");

        Dialect dialect = new MySqlDialect();
        ModelSpec base = modelFor("hotel_trade", dialect);
        ModelSpec guarded = new ModelSpec(base.name(), base.displayName(), base.fields(),
                base.operators(), base.limits(),
                new Predicate.Comparison("member_level", CompareOp.NE, new Literal.Str("bronze")),
                base.engine(), base.weekStart(), base.physical(), base.grain(), base.comparePolicy());

        ValidatingQueryService service = new ValidatingQueryService(
                new ModelRegistry().with(guarded),
                JdbcExecutor.forUrl(URL, USER, PASSWORD, dialect),
                (m, actor) -> new Predicate.Comparison(
                        "seller_nick", CompareOp.EQ, new Literal.Str("亚朵酒店")));

        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "page": { "limit": 10 },
              "context": { "tenant": "t", "actor": "seller:亚朵酒店", "purpose": "rls" } }
            """;
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(guarded))
                .validate(M.readTree(json));
        assertTrue(vr.valid(), () -> "用例本身没通过校验: " + vr.violations());

        QueryResponse resp = service.submit(SubmitRequest.of(vr.query()));
        assertTrue(resp.succeeded(), () -> String.valueOf(resp.errorOpt().orElse(null)));

        List<List<String>> rows = transpose(resp.result().columns());
        assertEquals(List.of(List.of("3700.00")), rows,
                "5800 说明只生效了模型那条过滤，主体级的被吞了");
    }

    /**
     * 幂等键不能只按调用方给的字符串查。
     *
     * <p>那个字符串是调用方自己编的，两个前端实例都用 {@code "retry-1"}
     * 是完全现实的情况。只按它查，后来者会拿到前者的响应本体 ——
     * 另一个主体、另一组 select，而 status 是 SUCCEEDED。
     * 校验与行级安全全在那个 return 之后，一次都不会跑。
     */
    @org.junit.jupiter.api.Test
    void idempotencyKeyIsScopedToActorAndQuery() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                "MySQL 不可用，跳过");

        Dialect dialect = new MySqlDialect();
        ModelSpec model = modelFor("hotel_trade", dialect);
        ModelRegistry registry = new ModelRegistry().with(model);
        ValidatingQueryService service = new ValidatingQueryService(
                registry, JdbcExecutor.forUrl(URL, USER, PASSWORD, dialect), null);

        String template = """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "%s", "as": "v" },
                          { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "page": { "limit": 10 },
              "context": { "tenant": "%s", "actor": "%s", "purpose": "idem" } }
            """;

        QueryResponse a = service.submit(new SubmitRequest(
                new QueryValidator(registry)
                        .validate(M.readTree(template.formatted("city", "t1", "user:a")))
                        .query(),
                "retry-1"));
        QueryResponse b = service.submit(new SubmitRequest(
                new QueryValidator(registry)
                        .validate(M.readTree(template.formatted("member_level", "t2", "user:b")))
                        .query(),
                "retry-1"));

        assertTrue(a.succeeded() && b.succeeded());
        assertNotSame(a, b, "不同主体、不同查询，用同一个 key 拿到了同一个响应对象");

        // A 按 city 分组，B 按 member_level 分组 —— 返回的值必须各是各的
        List<String> aValues = a.result().columns().get(0).values();
        List<String> bValues = b.result().columns().get(0).values();
        assertTrue(aValues.contains("北京"), "A 应当拿到 city 的取值，实际: " + aValues);
        assertTrue(bValues.contains("gold"),
                "B 拿到的不是自己请求的分组 —— 那是 A 的响应。实际: " + bValues);

        // 同一主体、同一查询、同一 key：这时才该命中缓存
        QueryResponse again = service.submit(new SubmitRequest(
                new QueryValidator(registry)
                        .validate(M.readTree(template.formatted("city", "t1", "user:a")))
                        .query(),
                "retry-1"));
        assertSame(a, again, "同主体同查询同 key 应当命中幂等缓存，否则重试就白设了");
    }

    /**
     * 前置语句必须真的送到会话上，不能只是「没报错」。
     *
     * <p>{@code hint/max-execution-time @postgres} 那条用例通过，只证明查询
     * 返回了 7500 —— 它<b>不能</b>证明 {@code SET statement_timeout} 发出去了。
     * 前置语句被静默丢掉时，那条用例照样绿。这正是这个仓库反复吃亏的形状：
     * 声明走完了整条链路，最后一步无声作废。
     *
     * <p>所以这里直接查会话设置。用一个 close 为空操作的代理连接，
     * 让执行器用完之后连接还活着，才能回头问它。
     */
    @org.junit.jupiter.api.Test
    void postgresPreambleActuallyReachesTheSession() throws Exception {
        Engine pg = engine("postgres");
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason(pg) == null,
                "Postgres 不可用，跳过");

        Dialect dialect = new PostgresDialect();
        ModelSpec model = modelFor("hotel_trade", dialect);

        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "page": { "limit": 10 },
              "options": { "hints": { "maxExecutionMs": 5000 } },
              "context": { "tenant": "t", "actor": "a", "purpose": "preamble" } }
            """;
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree(json));
        assertTrue(vr.valid(), () -> "用例本身没通过校验: " + vr.violations());

        try (Connection real = DriverManager.getConnection(pg.url(), pg.user(), pg.password())) {
            Connection nonClosing = (Connection) java.lang.reflect.Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) ->
                            "close".equals(method.getName()) ? null : method.invoke(real, args));

            JdbcExecutor executor = new JdbcExecutor(() -> nonClosing, dialect);
            SqlStatement stmt = executor.toSql(vr.query(), model);
            assertEquals("SET statement_timeout = 5000", stmt.preamble(),
                    "Postgres 的超时是会话设置，不是语句内提示");
            assertFalse(stmt.sql().contains("statement_timeout"),
                    "前置语句绝不能拼进主语句 —— 那是多语句注入面");

            QueryResponse resp = executor.execute(vr.query(), model, "test_preamble");
            assertTrue(resp.succeeded(), () -> String.valueOf(resp.errorOpt().orElse(null)));

            try (Statement st = real.createStatement();
                 ResultSet rs = st.executeQuery("SHOW statement_timeout")) {
                assertTrue(rs.next());
                assertEquals("5s", rs.getString(1),
                        "会话设置没变 —— 说明前置语句被静默丢掉了");
            }
        }
    }

    // ------------------------------------------------------------------ 断言

    private static void assertSchema(String name, JsonNode expected, List<ColumnSchema> actual) {
        assertEquals(expected.size(), actual.size(), name + " 结果列数不符");
        for (int i = 0; i < expected.size(); i++) {
            JsonNode e = expected.get(i);
            ColumnSchema a = actual.get(i);
            String at = name + " 第 " + i + " 列";
            assertEquals(e.get("name").asText(), a.name(), at + " 别名不符");
            assertEquals(e.get("kind").asText(), a.kind().name().toLowerCase(), at + " kind 不符");
            assertEquals(e.get("type").asText(), a.type().name().toLowerCase(), at + " 语义类型不符");
            // unit / displayName 只在用例显式声明时校验。写 JSON null 表示
            // 【这一列应当没有单位】—— 时间分量抽出来的是「第几月」，
            // 那个字段的 CNY 之类跟它没有关系，钉住「被清掉了」才有意义
            if (e.has("unit")) {
                String want = e.get("unit").isNull() ? null : e.get("unit").asText();
                assertEquals(want, a.unit(), at + " unit 不符");
            }
            if (e.has("displayName")) {
                String want = e.get("displayName").isNull() ? null : e.get("displayName").asText();
                assertEquals(want, a.displayName(), at + " displayName 不符");
            }
            // decimal 列的精度自述。写 null 表示【说不清】，那也是一个要钉住的裁决 ——
            // 「不知道标度」与「标度 0」是两件事
            if (e.has("scale")) {
                Integer want = e.get("scale").isNull() ? null : e.get("scale").asInt();
                assertEquals(want, a.scale(), at + " scale 不符");
            }
            if (e.has("roundingMode")) {
                String want = e.get("roundingMode").isNull() ? null : e.get("roundingMode").asText();
                assertEquals(want, a.roundingMode(), at + " roundingMode 不符");
            }
        }
    }

    /**
     * 行比对。
     *
     * <p>期望里的 JSON {@code null} 表示<b>该单元格是 SQL NULL</b>，
     * 与空字符串是两回事 —— 压成一件就再也分不开了。
     */
    private static void assertRows(String name, JsonNode expected, List<List<String>> actual) {
        assertEquals(expected.size(), actual.size(),
                name + " 行数不符\n  期望: " + expected + "\n  实际: " + actual);
        for (int r = 0; r < expected.size(); r++) {
            JsonNode er = expected.get(r);
            List<String> ar = actual.get(r);
            assertEquals(er.size(), ar.size(), name + " 第 " + r + " 行列数不符");
            for (int cIdx = 0; cIdx < er.size(); cIdx++) {
                JsonNode cell = er.get(cIdx);
                String expectedCell = cell.isNull() ? null : cell.asText();
                assertEquals(expectedCell, ar.get(cIdx),
                        name + " 第 " + r + " 行第 " + cIdx + " 列不符"
                        + "\n  期望行: " + er + "\n  实际行: " + ar);
            }
        }
    }

    /** 列式转行式。仅用于比对与打印 —— 协议对外始终是列式的。 */
    private static List<List<String>> transpose(List<Column> columns) {
        List<List<String>> rows = new ArrayList<>();
        if (columns.isEmpty()) return rows;
        int height = columns.get(0).size();
        for (int r = 0; r < height; r++) {
            List<String> row = new ArrayList<>(columns.size());
            for (Column col : columns) {
                boolean isNull = r < col.nulls().size() && col.nulls().get(r);
                row.add(isNull ? null : col.values().get(r));
            }
            rows.add(row);
        }
        return rows;
    }
    /**
     * {@code comparePolicy=strict}：<b>整个对比期一行都没有</b>时拒绝。
     *
     * <p>与 {@code compare/lenient-returns-nulls-for-an-empty-period} 配对 ——
     * 同一条查询、同一批数据，只有模型上那一句声明不同：
     *
     * <pre>
     *   hotel_trade          comparePolicy 缺省 = strict  → COMPARE_PERIOD_NO_DATA
     *   hotel_trade_lenient  comparePolicy = lenient      → 照常返回，对比列全 NULL
     * </pre>
     *
     * <p><b>没有这一对，两种策略可以被实现成同一件事而两条用例都绿。</b>
     *
     * <p>写在这里而不是写进 {@code execution-cases.json}：那个文件的 expect
     * 是「schema + rows」，表达不了「期望一个错误码」。
     *
     * <h2>它拦的不是「某个分组没上期」</h2>
     *
     * <p>{@code compare/mom-value-*} 那条里 2026-01 的对比值就是 NULL
     * （上期 2025-12 没数据），而它<b>照常返回</b> —— 那是真实答案。
     * 逐行拒绝会让「二月份没生意」把整张报表打挂。
     */
    @org.junit.jupiter.api.Test
    void strictComparePolicyRefusesAnEntirelyEmptyComparisonPeriod() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(unavailableReason() == null,
                () -> "引擎不可用，跳过: " + unavailableReason());

        ModelSpec strict = ModelSpecReader.fromPath(
                conformanceDir().resolve("model.hotel_trade.json"));
        assertEquals(dev.sqp.meta.ComparePolicy.STRICT, strict.comparePolicy(),
                "缺省就该是严格 —— 与协议里所有其它默认同向");

        // seed 数据全在 2026 年，所以 P1Y 的对比期一行都没有
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(strict))
                .validate(M.readTree("""
                    { "model": "hotel_trade",
                      "select": [ { "kind": "dimension", "field": "order_time",
                                    "granularity": "month", "as": "ds" },
                                  { "kind": "measure", "measure": "gmv", "as": "y",
                                    "compare": { "offset": "P1Y", "output": "value" } } ],
                      "where": { "type": "between", "field": "order_time",
                                 "lower": { "t": "date", "v": "2026-01-01" },
                                 "upper": { "t": "date", "v": "2026-03-31" },
                                 "lowerInclusive": true, "upperInclusive": true },
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """));
        assertTrue(vr.valid(), () -> "校验期不该拒: " + vr.violations());

        for (Engine e : ENGINES) {
            JdbcExecutor ex = JdbcExecutor.forUrl(e.url(), e.user(), e.password(),
                    dialectOf(e.family()));
            QueryResponse resp = ex.execute(vr.query(), strict, "strict-test");
            assertNotNull(resp.error(), () -> e.family() + ": 严格策略下整期空白必须拒");
            assertEquals("COMPARE_PERIOD_NO_DATA", resp.error().code(), e.family());
            assertTrue(resp.error().message().contains("y"),
                    () -> e.family() + ": 报错要说清是哪一列: " + resp.error().message());
        }
    }

}
