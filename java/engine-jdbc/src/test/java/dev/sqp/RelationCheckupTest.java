package dev.sqp;

import dev.sqp.checkup.Checkup;
import dev.sqp.checkup.CheckupCode;
import dev.sqp.checkup.Finding;
import dev.sqp.checkup.ModelCheckup;
import dev.sqp.checkup.Severity;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelSpec;
import dev.sqp.sql.Dialect;
import dev.sqp.sql.MySqlDialect;
import dev.sqp.sql.PostgresDialect;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 关系体检的执行验证 —— <b>在两个真引擎上量</b>。
 *
 * <h2>这个测试类存在的理由</h2>
 *
 * <p>体检器要证伪的是「模型说的跟数据一致吗」，所以它<b>只能</b>对着真数据测。
 * 拿一个假的结果集喂给它，测的是断言写得对不对，不是体检器量得对不对。
 *
 * <h2>为什么必须有一个【故意写错】的模型</h2>
 *
 * <p>{@code conformance/} 里的模型都是对的 —— 对着它们跑，体检器永远返回
 * 「没有 VIOLATION」，而<b>一个把什么都放行的体检器也会返回同一个结果</b>。
 * 所以加了 {@code model.hotel_trade_badgrain.json}：它和
 * {@code hotel_trade_rel} 只差一处 —— {@code tags} 关系的粒度从
 * {@code ["mobile","tag"]} 改成了 {@code ["mobile"]}。
 *
 * <p>那句声明<b>lint 全绿</b>（合法的列名数组），而数据说它是假的：
 * {@code trade_tag} 里 13800000001 有两行。改完之后连接键覆盖了粒度，
 * 基数被推导成 {@code toOne} —— 「最多匹配一行」，而实测最多两行。
 * <b>这正是那一类没人会来报障的错。</b>
 *
 * <h2>两个引擎必须给出同一份报告</h2>
 *
 * <p>探针 SQL 是三个引擎通用的写法（{@code GROUP BY} 而不是多列
 * {@code COUNT(DISTINCT)}）。「通用」这句话得有人验 —— 所以有一条用例
 * 断言两个引擎的发现<b>逐条相同</b>，包括量出来的数字。
 */
class RelationCheckupTest {

    private record Engine(String family, String url, String user, String password,
                          Dialect dialect) {}

    private static String env(String k, String fallback) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static final List<Engine> ENGINES = List.of(
            // 连接参数与 JdbcExecutionTest 一字不差 —— 那边的注释说明了
            // characterEncoding 为什么不是可选项（不声明时中文过滤静默匹配不到）
            new Engine("mysql",
                    env("SQP_MYSQL_URL", "jdbc:mysql://127.0.0.1:13306/sqp"
                            + "?characterEncoding=UTF-8&connectionCollation=utf8mb4_0900_ai_ci"),
                    env("SQP_MYSQL_USER", "root"), env("SQP_MYSQL_PASSWORD", "sqp"),
                    new MySqlDialect()),
            new Engine("postgres",
                    env("SQP_POSTGRES_URL",
                            "jdbc:postgresql://127.0.0.1:15432/sqp?stringtype=unspecified"),
                    env("SQP_POSTGRES_USER", "sqp"), env("SQP_POSTGRES_PASSWORD", "sqp"),
                    new PostgresDialect()));

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelSpec model(String name) throws Exception {
        return ModelSpecReader.fromPath(conformanceDir().resolve("model." + name + ".json"));
    }

    /** 探活。连不上就跳过并说清原因 —— 不是让没起容器的人以为代码坏了。 */
    private static String unavailable(Engine e) {
        try (Connection c = DriverManager.getConnection(e.url(), e.user(), e.password())) {
            return c.isValid(3) ? null : "连接无效";
        } catch (Exception ex) {
            return ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
    }

    private static void skipIfDown() {
        List<String> down = new ArrayList<>();
        for (Engine e : ENGINES) {
            String why = unavailable(e);
            if (why != null) down.add(e.family() + ": " + why);
        }
        Assumptions.assumeTrue(down.isEmpty(),
                () -> "引擎不可用，跳过（docker compose up -d）: " + down);
    }

    private static Checkup checkup(Engine e, String modelName) throws Exception {
        try (Connection c = DriverManager.getConnection(e.url(), e.user(), e.password())) {
            return ModelCheckup.run(model(modelName), e.dialect(), c);
        }
    }

    /** 发现的可比较形态：码 + 位置 + 量出来的数字。<b>消息不比</b> —— 那是给人看的。 */
    private static List<String> shape(Checkup c) {
        return c.findings().stream()
                .map(f -> f.code() + " @ " + f.target() + " " + f.measured())
                .sorted().toList();
    }

    // ------------------------------------------------------------ 正确的模型

    @Test
    void aCorrectModelHasNoViolation() throws Exception {
        skipIfDown();
        for (Engine e : ENGINES) {
            Checkup c = checkup(e, "hotel_trade_rel");
            assertTrue(c.publishable(),
                    () -> e.family() + ": 正确的模型不该有 VIOLATION，实际: " + c.of(Severity.VIOLATION));
        }
    }

    /**
     * 孤儿行：把数字钉死，因为<b>那几个数就是产品要给作者看的东西</b>。
     *
     * <p>{@code hotel_trade_rel} 的三条关系各有各的情况，seed 数据是真值：
     *
     * <table border="1">
     *   <caption>10 单事实数据上的实测</caption>
     *   <tr><th>关系</th><th>kind</th><th>孤儿行</th><th>后果</th></tr>
     *   <tr><td>{@code seller}</td><td>left</td><td>3</td>
     *       <td>保留，商家字段为 NULL —— INFO</td></tr>
     *   <tr><td>{@code seller_required}</td><td>inner</td><td>3</td>
     *       <td><b>丢 3 单</b>（dim_seller 故意缺一个商家）—— WARNING</td></tr>
     *   <tr><td>{@code tags}</td><td>inner</td><td>5</td>
     *       <td><b>丢 5 单</b>（那 5 单一个标签都没有）—— WARNING</td></tr>
     * </table>
     *
     * <p>第三行是我写这条用例时没想到的：一开始断言「正好一条 inner 丢行」，
     * 而实际有两条。<b>体检器是对的，断言是错的</b> ——
     * 「按标签筛选」这件事会悄悄丢掉所有没打标签的订单，
     * 这恰恰是这个体检最该说出来的一类事。
     */
    @Test
    void orphanRowsAreReportedWithExactCountsAndTheRightSeverity() throws Exception {
        skipIfDown();
        for (Engine e : ENGINES) {
            Checkup c = checkup(e, "hotel_trade_rel");
            Map<String, Long> orphansByTarget = new LinkedHashMap<>();
            Map<String, CheckupCode> codeByTarget = new LinkedHashMap<>();
            for (Finding f : c.findings()) {
                if (f.code() == CheckupCode.RELATION_ORPHANS_DROPPED
                        || f.code() == CheckupCode.RELATION_ORPHANS_NULLED) {
                    orphansByTarget.put(f.target(), f.measured().get("orphanRows"));
                    codeByTarget.put(f.target(), f.code());
                }
            }

            assertEquals(Map.of(
                            "/physical/relations/0/kind", 3L,   // seller       left
                            "/physical/relations/1/kind", 3L,   // seller_req   inner
                            "/physical/relations/2/kind", 5L),  // tags         inner
                    orphansByTarget,
                    () -> e.family() + ": 孤儿行数与 seed 真值不符，实际: " + c.findings());

            assertEquals(CheckupCode.RELATION_ORPHANS_NULLED,
                    codeByTarget.get("/physical/relations/0/kind"),
                    () -> e.family() + ": left 只是列变 NULL —— INFO 档");
            assertEquals(CheckupCode.RELATION_ORPHANS_DROPPED,
                    codeByTarget.get("/physical/relations/1/kind"),
                    () -> e.family() + ": inner 会丢行 —— WARNING 档");
            assertEquals(CheckupCode.RELATION_ORPHANS_DROPPED,
                    codeByTarget.get("/physical/relations/2/kind"),
                    () -> e.family() + ": 按标签 inner 会丢掉没打标签的订单 —— WARNING 档");

            // 丢行不拦发布：作者可能真的想要 inner。拦下来只会让人学会点「忽略」
            assertTrue(c.publishable(),
                    () -> e.family() + ": 丢行是 WARNING 不是 VIOLATION");
        }
    }

    // ------------------------------------------------------- 故意写错的模型

    @Test
    void aFalseGrainIsCaughtAndBlocksPublish() throws Exception {
        skipIfDown();
        for (Engine e : ENGINES) {
            Checkup c = checkup(e, "hotel_trade_badgrain");

            List<Finding> bad = c.findings().stream()
                    .filter(f -> f.code() == CheckupCode.RELATION_GRAIN_NOT_UNIQUE).toList();
            assertEquals(1, bad.size(),
                    () -> e.family() + ": 应当正好抓到一条假粒度，实际: " + c.findings());

            Finding f = bad.get(0);
            assertEquals("/physical/relations/2/grain", f.target(),
                    () -> e.family() + ": 位置要指到那句声明上");
            assertEquals(2L, f.measured().get("maxDup"),
                    () -> e.family() + ": 13800000001 在 trade_tag 里有两行，"
                            + "所以最多的一组是 2 —— 这个数字就是「翻倍」的倍数");
            assertTrue(f.measured().get("rows") > f.measured().get("combos"),
                    () -> e.family() + ": 行数必须大于组合数，否则「不唯一」这句话没有依据");

            assertFalse(c.publishable(),
                    () -> e.family() + ": 假粒度必须拦住发布 —— 它的后果是静默算错");
        }
    }

    @Test
    void theSameModelLintsCleanWhichIsExactlyThePoint() throws Exception {
        // 体检存在的全部理由：这份模型【过得了 lint】。
        // lint 查的是内部一致性，["mobile"] 是一个合法的列名数组。
        // 数据说它是假的 —— 而只有连上库才知道。
        ModelSpec m = model("hotel_trade_badgrain");
        var r = dev.sqp.meta.ModelLinter.lint(m);
        assertTrue(r.violations().isEmpty(),
                () -> "这份模型必须 lint 全绿，否则它证明不了体检的必要性: " + r.violations());
    }

    // ------------------------------------------------------------ 跨引擎一致

    @Test
    void bothEnginesProduceTheSameReport() throws Exception {
        skipIfDown();
        Map<String, List<String>> byEngine = new LinkedHashMap<>();
        for (Engine e : ENGINES) byEngine.put(e.family(), shape(checkup(e, "hotel_trade_badgrain")));

        List<String> mysql = byEngine.get("mysql");
        List<String> postgres = byEngine.get("postgres");
        assertEquals(mysql, postgres,
                "探针 SQL 号称三个引擎通用 —— 两个引擎给出不同的报告就说明它不通用");
        assertFalse(mysql.isEmpty(), "空报告比对不出任何东西");
    }

    // ------------------------------------------------- 抄来的规则会漂：钉住它

    @Test
    void aSchemaQualifiedTableNameIsHandledTheSameWayAsInSqlBuilder() throws Exception {
        skipIfDown();
        // ModelCheckup.table() 抄了 SqlBuilder 的规则：带点的原样透传，不加引号。
        // 抄来的规则会漂，所以这里真的对着 fliggy_dw.dwd_htl_trade_di 跑一遍 ——
        // 规则要是漂了，SQL 会直接报表不存在。
        for (Engine e : ENGINES) {
            Checkup c = assertDoesNotThrow(() -> checkup(e, "hotel_trade_part"),
                    () -> e.family() + ": 库名限定的表名没被正确处理");
            assertEquals("hotel_trade_part", c.model());
            assertEquals(e.family(), c.family());
        }
    }
}
