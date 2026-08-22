package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.*;
import dev.sqp.model.Literal;
import dev.sqp.model.Query;
import dev.sqp.sql.*;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SQL 生成与方言差异。
 *
 * <p>这组测试的目的是验证前面几轮做出的声明真的说得通，而不只是文档里的说法。
 */
class SqlGenerationTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    /** 用方言自己给出的引擎画像装配模型 —— 画像不是手写 JSON，而是从 Dialect 冒泡上来的。 */
    private static ModelSpec modelFor(Dialect d, boolean partitioned) throws Exception {
        String file = partitioned ? "model.hotel_trade_part.json" : "model.hotel_trade.json";
        ModelSpec base = ModelSpecReader.fromPath(conformanceDir().resolve(file));
        return new ModelSpec(base.name(), base.displayName(), base.fields(), base.operators(),
                base.limits(), null, d.engineSpec(), base.weekStart(), base.physical(),
                base.grain(), base.comparePolicy());
    }

    private static Query parse(ModelSpec model, String json) throws Exception {
        ModelRegistry reg = new ModelRegistry().with(model);
        ValidationResult r = new QueryValidator(reg).validate(M.readTree(json));
        assertTrue(r.valid(), () -> "查询未通过校验: " + r.violations());
        return r.query();
    }

    private static final String DEMO = """
        { "model": "%s",
          "select": [
            { "kind": "dimension", "field": "seller_nick", "as": "seller" },
            { "kind": "dimension", "field": "order_time", "granularity": "day", "as": "ds" },
            { "kind": "measure", "measure": "gmv", "as": "gmv" },
            { "kind": "measure", "measure": "gmv",
              "where": { "type": "eq", "field": "member_level",
                         "value": { "t": "string", "v": "vip" } }, "as": "gmv_vip" } ],
          "where": { "type": "and", "operands": [
            { "type": "eq", "field": "seller_id", "value": { "t": "int", "v": 2986476987 } },
            { "type": "in", "field": "city",
              "values": [ { "t": "string", "v": "北京" }, { "t": "string", "v": "上海" } ] },
            { "type": "between", "field": "order_time",
              "lower": { "t": "date", "v": "2026-08-01" },
              "upper": { "t": "date", "v": "2026-08-21" },
              "lowerInclusive": true, "upperInclusive": false },
            { "type": "gte", "field": "gmv", "value": { "t": "decimal", "v": "1000" } } ] },
          "orderBy": [ { "ref": "gmv", "direction": "desc", "nulls": "last" } ],
          "page": { "limit": 100 },
          "context": { "tenant": "t", "actor": "a", "purpose": "demo" },
          "options": { "hints": { %s } } }
        """;

    // ------------------------------------------------------------------ 差异

    @Test
    void sameQueryTwoDialectsTwoSqls() throws Exception {
        Dialect mysql = new MySqlDialect();
        Dialect mc = new MaxComputeDialect();

        ModelSpec mysqlModel = modelFor(mysql, false);
        ModelSpec mcModel = modelFor(mc, true);

        SqlStatement a = new SqlBuilder(mysql).build(
                parse(mysqlModel, DEMO.formatted("hotel_trade", "\"maxExecutionMs\": 30000")),
                mysqlModel);
        SqlStatement b = new SqlBuilder(mc).build(
                parse(mcModel, DEMO.formatted("hotel_trade_part", "\"splitSize\": 256, \"priority\": 3")),
                mcModel);

        System.out.println("========== MySQL ==========\n" + a.display()
                + "\n  params: " + a.parameters()
                + "\n\n========== MaxCompute ==========\n" + b.display()
                + "\n  params: " + b.parameters() + "\n");

        // ① 时间截断的语法差异
        assertTrue(a.sql().contains("DATE(`order_time`)"), a.sql());
        assertTrue(b.sql().contains("DATETRUNC(`ds`, 'dd')"), b.sql());

        // ② NULLS LAST 的模拟方式不同，但都语义等价
        assertTrue(a.sql().contains("ISNULL(`gmv`) ASC, `gmv` DESC"), a.sql());
        assertTrue(b.sql().contains("IF(`gmv` IS NULL, 1, 0) ASC, `gmv` DESC"), b.sql());

        // ③ 分区列名替换：语义名 order_time -> 物理列 ds
        assertTrue(b.sql().contains("`ds` >="), b.sql());
        assertFalse(b.sql().contains("`order_time`"), "分区字段应已换成物理列名");

        // ④ filtered measure 都生成 CASE WHEN
        assertTrue(a.sql().contains("CASE WHEN") && b.sql().contains("CASE WHEN"));

        // ⑤ WHERE / HAVING 由字段性质推导：gmv 是指标，落 HAVING
        assertTrue(a.sql().contains("HAVING"), a.sql());
        assertFalse(a.sql().substring(0, a.sql().indexOf("HAVING")).contains("HAVING"));
    }

    // ------------------------------------------------ 表达不了就拒绝，不静默丢弃

    /**
     * 没有引擎画像的模型上，{@code fill} / {@code compare} / {@code scope=all}
     * 能一路走到生成器 —— 而它一样都生成不出来。
     *
     * <p>{@code SqlBuilder} 的类注释曾经写着「校验期就已拒绝，因此这里永远见不到」。
     * <b>那句话只在模型声明了引擎画像时成立</b>：能力检查在没有画像时
     * <b>整体跳过</b>（刻意的，「存量模型不受影响」）。控制台会用
     * {@code Catalog.withEngine} 注入画像所以碰不到，但直接用 SDK 注册一个
     * 裸模型的人会碰到 —— Python 那边根本没有方言层，模型永远是裸的。
     *
     * <p>丢掉它们的后果是<b>看着完全正常的错结果</b>：时间序列带着窟窿返回、
     * schema 里写着的同环比列不存在。所以一律抛。
     *
     * <p><b>{@code scope=all} 曾经也在这张名单上</b>，因为它同样要窗口函数。
     * 现在生成器产得出来了（{@code SUM(SUM(x)) OVER ()}），所以它移到了下面那条
     * 正面用例里 —— 而 {@code fill} 要的是<b>造出不存在的行</b>
     * （{@code generate_series} / 递归 CTE），不是窗口函数，那是另一套机制。
     */
    @Test
    void whatThisBuilderCannotExpressIsRefusedNotDropped() throws Exception {
        // 刻意【不】注入引擎画像 —— 那正是这条路径的前提
        ModelSpec bare = ModelSpecReader.fromPath(
                conformanceDir().resolve("model.hotel_trade.json"));
        assertFalse(bare.hasEngine(), "这条用例的前提是模型没有引擎画像");

        record Case(String name, String json, String expected) {}
        for (Case c : List.of(
                new Case("fill", """
                    { "model": "hotel_trade",
                      "select": [ { "kind": "dimension", "field": "order_time",
                                    "granularity": "day", "as": "ds",
                                    "fill": { "mode": "zero" } } ],
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """, "fill needs window functions"),
                new Case("fill-data-bounds", """
                    { "model": "hotel_trade",
                      "select": [ { "kind": "dimension", "field": "order_time",
                                    "granularity": "month", "as": "ds",
                                    "fill": { "mode": "previous", "range": "dataBounds" } } ],
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """, "fill needs window functions"))) {

            // 【本轮删掉了两条 compare 用例】：它们现在产得出来了。
            // 但光删是不够的 —— 删掉「反面」不等于换上了「正面」：
            // 把实现改回「一律拒绝 compare」，这条用例照样全绿。
            // 正面那一半在 compareIsProducibleWithoutAnEngineProfile。
            //
            // 校验期确实放行了 —— 这正是问题所在
            ModelRegistry reg = new ModelRegistry().with(bare);
            ValidationResult vr = new QueryValidator(reg).validate(M.readTree(c.json()));
            assertTrue(vr.valid(),
                    () -> c.name() + " 没有引擎画像时校验期本就放行: " + vr.violations());

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new SqlBuilder(new MySqlDialect()).build(vr.query(), bare),
                    c.name() + " 生成不出来就该拒绝，不能悄悄不生成");
            assertTrue(e.getMessage().contains(c.expected()),
                    () -> c.name() + " 的报错要说清是哪一样东西: " + e.getMessage());
        }
    }

    /**
     * {@code compare} 在<b>没有引擎画像</b>的模型上产得出来，而且长着自连接的样子。
     *
     * <p>这条是上一条的<b>正面</b>。上一条断言「产不出来的东西一律拒绝」，
     * 而把 compare 从它的清单里删掉之后，<b>实现改回「一律拒绝」它照样全绿</b> ——
     * 一条不变量有正反两面时，删掉反面那一半不等于换成了正面那一半。
     *
     * <p>断言到 SQL 文本这一层是刻意的：结果对不对由执行用例在两个引擎上验，
     * 这里要钉住的是<b>形状</b> —— 走的是自连接而不是 {@code LAG}。
     * {@code LAG} 也能让某些用例出正确的数，但它取的是「上一行」不是「上一期」，
     * 中间有空洞时会静默给错答案。
     */
    @Test
    void compareIsProducibleWithoutAnEngineProfileAndUsesASelfJoin() throws Exception {
        ModelSpec bare = ModelSpecReader.fromPath(
                conformanceDir().resolve("model.hotel_trade.json"));
        assertFalse(bare.hasEngine(), "这条用例的前提是模型没有引擎画像");
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(bare))
                .validate(M.readTree("""
                    { "model": "hotel_trade",
                      "select": [ { "kind": "dimension", "field": "order_time",
                                    "granularity": "month", "as": "ds" },
                                  { "kind": "measure", "measure": "gmv", "as": "yoy",
                                    "compare": { "offset": "P1Y", "output": "ratio" } } ],
                      "where": { "type": "between", "field": "order_time",
                                 "lower": { "t": "date", "v": "2026-01-01" },
                                 "upper": { "t": "date", "v": "2026-12-31" },
                                 "lowerInclusive": true, "upperInclusive": true },
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """));
        assertTrue(vr.valid(), () -> "校验期不该拒: " + vr.violations());

        SqlStatement st = assertDoesNotThrow(
                () -> new SqlBuilder(new MySqlDialect()).build(vr.query(), bare),
                "compare 现在产得出来了");
        String sql = st.sql();

        assertTrue(sql.contains("LEFT JOIN"),
                () -> "上期取不到值时当期那一行必须留下 —— INNER 会让整行消失:\n" + sql);
        assertTrue(sql.contains("sqp_cur") && sql.contains("sqp_prev0"),
                () -> "自连接的两侧都要在:\n" + sql);
        assertTrue(sql.contains("INTERVAL 12 MONTH"),
                () -> "上期的桶标签要前移 P1Y = 12 个月，好与当期对齐:\n" + sql);
        assertTrue(sql.contains("IS NULL OR") && sql.contains("= 0 THEN NULL"),
                () -> "B 为 0 或 NULL 时 ratio 必须是 NULL（semantics.md §2.3）——"
                        + "Postgres 的除零是【抛异常】，不挡住的话同一条查询"
                        + "在一个引擎上返回结果、在另一个上失败:\n" + sql);

        // 过滤边界回移了一年，而且是【绑参】不是拼进 SQL 文本
        assertTrue(st.parameters().contains("2025-01-01")
                        && st.parameters().contains("2025-12-31"),
                () -> "上期的过滤边界要回移一年: " + st.parameters());
    }

    /**
     * {@code scope=all} 在<b>没有引擎画像</b>的模型上也产得出来。
     *
     * <p>与上一条配对：那条守的是「产不出来就抛」，这条守的是
     * <b>「产得出来就别抛」</b>。少了这条，把 {@code scope=all} 改回「一律拒绝」
     * 也会全绿 —— 而那正是它之前的状态。
     *
     * <p>没有画像这个前提要紧：能力检查在没有画像时整体跳过，
     * 所以这条路径上<b>只有生成器</b>能决定行不行。
     */
    @Test
    void scopeAllIsProducibleEvenWithoutAnEngineProfile() throws Exception {
        ModelSpec bare = ModelSpecReader.fromPath(
                conformanceDir().resolve("model.hotel_trade.json"));
        assertFalse(bare.hasEngine(), "这条用例的前提是模型没有引擎画像");

        Query q = parse(bare, """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "c" },
                          { "kind": "measure", "measure": "gmv", "as": "g",
                            "scope": "all" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """);
        String sql = new SqlBuilder(new MySqlDialect()).build(q, bare).sql();
        assertTrue(sql.contains("SUM(SUM(`gmv`)) OVER ()"),
                "全量合计要把各组的结果再合一次：\n" + sql);
    }

    // -------------------------------------------------------------- 别名转义

    /**
     * 输出别名是<b>请求来的、会进入 SQL 文本的唯一一样东西</b>。
     *
     * <p>值一律绑成 {@code ?}，别名不行 —— 它是标识符，只能靠<b>引号翻倍</b>。
     * 所以「注入免疫」这个论点在这一处依赖的不是绑定参数。
     *
     * <p>可执行的两个引擎由 {@code execution-cases.json} 按结果集验证（把翻倍
     * 拆掉，MySQL 报「参数越界」—— 别名里的 {@code --} 把 WHERE 连同占位符一起
     * 注释掉了；Postgres 报 {@code syntax error at or near "AS"}）。
     * 这里补的是 <b>MaxCompute</b>，它接不上集群，只有字符串断言这一条路。
     *
     * <p><b>期望值是手写死的，不是拿 {@code d.quote()} 算出来的</b> ——
     * 后者与被测代码是同一个调用，断言等于什么都没说。
     *
     * <p style="color:#a00"><b>已知的假设</b>：{@code MaxComputeDialect.quote}
     * 是 MySQL 那份的逐字复制，「反引号翻倍」这条规则在 MaxCompute 上
     * <b>没有被验证过</b>。这条用例钉住的是当前行为，不是「已确认正确」。
     * 见 HANDOFF §8。
     */
    @Test
    void aliasesAreQuotedNotInterpolated() throws Exception {
        // 同时带上两个引擎的引号字符、一个逗号、一段会多造一列的子查询、以及注释符
        String hostile = "gmv`\" , (SELECT 1) AS x --";
        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "city" },
                          { "kind": "measure", "measure": "gmv", "as": "%s" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """.formatted("gmv`\\\" , (SELECT 1) AS x --");

        record Expect(Dialect dialect, String quoted, char delimiter) {}
        for (Expect e : List.of(
                new Expect(new MySqlDialect(),      "`gmv``\" , (SELECT 1) AS x --`",   '`'),
                new Expect(new MaxComputeDialect(), "`gmv``\" , (SELECT 1) AS x --`",   '`'),
                new Expect(new PostgresDialect(),   "\"gmv`\"\" , (SELECT 1) AS x --\"", '"'))) {

            ModelSpec model = modelFor(e.dialect(), false);
            String sql = new SqlBuilder(e.dialect()).build(parse(model, json), model).sql();

            assertTrue(sql.contains(e.quoted()),
                    e.dialect().family() + " 别名没有按引号翻倍转义:\n" + sql);

            // 定界符必须成对。别名里那一个引号字符没被翻倍的话，总数会是奇数 ——
            // 这条不依赖具体写法，任何漏翻倍都会破坏它
            long delimiters = sql.chars().filter(c -> c == e.delimiter()).count();
            assertEquals(0, delimiters % 2,
                    e.dialect().family() + " 定界符数量是奇数，说明有一处没翻倍:\n" + sql);
        }
    }

    // ----------------------------------------------------- 时间分量抽取

    /**
     * 三个方言的 {@code dayOfWeek} 都必须产出<b>协议钉死的 ISO 编号</b>。
     *
     * <p>可执行的两个引擎由 {@code execution-cases.json} 按结果值验证，
     * 那才是真正的证明。这里补的是 <b>MaxCompute</b> —— 它接不上集群，
     * 只有字符串断言这一条路（§8 里已经接受的不对称）。
     *
     * <p>断言写成「不许出现 {@code DAYOFWEEK(}」而不是「必须等于某个串」：
     * 前者盯住的是<b>那个具体的错误</b> —— 名字最像、最容易被顺手写上、
     * 而恰恰是错的那个函数。MySQL 的 {@code DAYOFWEEK()} 是周日 = 1，
     * MaxCompute 没有这个函数名但直觉同样会往那儿去。
     */
    @Test
    void dayOfWeekIsIsoNumberedInEveryDialect() throws Exception {
        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "order_time",
                            "datePart": "dayOfWeek", "as": "dow" },
                          { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """;
        for (Dialect d : List.of(new MySqlDialect(), new PostgresDialect(), new MaxComputeDialect())) {
            ModelSpec model = modelFor(d, false);
            String sql = new SqlBuilder(d).build(parse(model, json), model).sql();

            // 周日 = 1 的那一套绝不能出现
            assertFalse(sql.contains("DAYOFWEEK("),
                    d.family() + " 用了周日=1 的 DAYOFWEEK()，协议要的是 ISO 周一=1: " + sql);
            assertFalse(sql.contains("EXTRACT(DOW"),
                    d.family() + " 用了周日=0 的 EXTRACT(DOW)，协议要的是 ISODOW: " + sql);

            // 且必须是移位到 ISO 之后的形态
            boolean iso = sql.contains("WEEKDAY(") && sql.contains("+ 1")
                       || sql.contains("ISODOW");
            assertTrue(iso, d.family() + " 没有把星期编号移到 ISO 基准: " + sql);
        }
    }

    /**
     * 抽取出来的是整数，所以 Postgres 那份必须显式 {@code ::int}。
     *
     * <p>{@code EXTRACT} 返回 {@code numeric}，MySQL 返回整数。不转换的话
     * 两个引擎的列类型自述对不上，而两边都「成功」了 ——
     * 与 {@code truncate} 里那个 {@code ::date} 是同一条原则。
     */
    @Test
    void postgresCastsExtractBackToInt() throws Exception {
        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "order_time",
                            "datePart": "monthOfYear", "as": "mon" },
                          { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """;
        Dialect pg = new PostgresDialect();
        ModelSpec model = modelFor(pg, false);
        String sql = new SqlBuilder(pg).build(parse(model, json), model).sql();
        assertTrue(sql.contains("EXTRACT(MONTH FROM \"order_time\")::int"), sql);
    }

    // -------------------------------------------------------------- 注入免疫

    @Test
    void everyLiteralBecomesABoundParameterNeverText() throws Exception {
        Dialect mc = new MaxComputeDialect();
        ModelSpec model = modelFor(mc, true);
        SqlStatement s = new SqlBuilder(mc).build(
                parse(model, DEMO.formatted("hotel_trade_part", "")), model);

        // 协议层保证「没有字段能承载 SQL 片段」，这一层保证
        // 「【请求来的值】绝不进入 SQL 文本」。别名是例外 ——
        // 它是标识符、绑不了参数，由 aliasesAreQuotedNotInterpolated 单独盯着。
        //
        // 注意断言要写严谨：别名 gmv_vip 里也含 "vip"，按子串查会误报。
        // 真正该断言的是「SQL 文本里没有任何字符串字面量、没有任何请求来的数值」。
        // 断言的是「请求来的值」不出现，而不是「没有任何字符串字面量」——
        // DATETRUNC(x,'dd') 里的 'dd' 是方言自己生成的常量，与请求无关。
        for (String requestValue : new String[]{
                "2986476987", "20260801", "20260821", "北京", "上海", "'vip'", "1000"}) {
            assertFalse(s.sql().contains(requestValue),
                    "请求值不应出现在 SQL 文本里: " + requestValue + "\n" + s.sql());
        }
        assertTrue(s.sql().contains("`member_level` = ?"), s.sql());

        // 每个 ? 都对应参数列表里的一项，不多不少
        long placeholders = s.sql().chars().filter(c -> c == '?').count();
        assertEquals(placeholders, s.parameters().size(),
                "占位符与参数数量必须一致: " + s.sql() + " / " + s.parameters());
        assertTrue(s.parameters().containsAll(List.of(2986476987L, "北京", "上海", "vip")),
                s.parameters().toString());
    }

    // ---------------------------------------------------------- hint 名映射

    @Test
    void neutralHintNamesAreMappedToEngineNativeNames() throws Exception {
        Dialect mc = new MaxComputeDialect();
        ModelSpec model = modelFor(mc, true);
        SqlStatement s = new SqlBuilder(mc).build(
                parse(model, DEMO.formatted("hotel_trade_part",
                        "\"splitSize\": 256, \"priority\": 3, \"engineMode\": \"batch\"")),
                model);

        // 调用方写的是中立名，落到 SQL 里才变成引擎原生名
        assertEquals("""
                set odps.sql.session.mode=batch;
                set odps.instance.priority=3;
                set odps.sql.mapper.split.size=256;""", s.preamble());
        assertFalse(s.sql().contains("odps."), "原生名不该出现在 SQL 主体里");
    }

    /**
     * 提示的位置和提示的内容一样要紧。
     *
     * <p>MySQL 的优化器提示必须紧跟 {@code SELECT}。写在语句之前，MySQL 只当它是
     * 普通注释：语句照跑、结果照对、限制悄悄不生效 —— 提示走完了
     * 「白名单 → 校验 → 中立名映射」整条链路，最后一步无声作废。
     * 这条断言就是为了不让它被改回去。
     */
    @Test
    void mysqlHintMustSitInsideTheSelectStatement() throws Exception {
        Dialect mysql = new MySqlDialect();
        ModelSpec model = modelFor(mysql, false);
        SqlStatement s = new SqlBuilder(mysql).build(
                parse(model, DEMO.formatted("hotel_trade", "\"maxExecutionMs\": 30000")), model);

        assertTrue(s.sql().startsWith("SELECT /*+ MAX_EXECUTION_TIME(30000) */ "),
                "提示必须紧跟 SELECT，否则被当成注释:\n" + s.sql());
        assertEquals("", s.preamble(), "MySQL 没有前置语句这一说");
        assertFalse(s.display().startsWith("/*+"),
                "提示出现在语句之前就是无效的 —— 这正是当初的 bug");
    }

    // ------------------------------------------------------ 分区值格式化

    @Test
    void semanticDateBecomesPhysicalPartitionFormat() throws Exception {
        Dialect mc = new MaxComputeDialect();
        ModelSpec model = modelFor(mc, true);
        SqlStatement s = new SqlBuilder(mc).build(
                parse(model, DEMO.formatted("hotel_trade_part", "")), model);

        // 调用方传的是 {"t":"date","v":"2026-08-01"}，物理层拿到的是 "20260801"
        assertTrue(s.parameters().contains("20260801"), s.parameters().toString());
        assertTrue(s.parameters().contains("20260821"), s.parameters().toString());
        assertFalse(s.parameters().contains("2026-08-01"), "语义层日期不该直接下推");
    }

    // ------------------------------------------------ 画像与实现不漂移

    @Test
    void declaredCapabilitiesGateWhatTheBuilderEverSees() throws Exception {
        // comparePeriod 两个方言都声明 unsupported —— 校验期就拒绝，
        // 【本轮改过】：comparePeriod 已经实现并改声明 native，
        // 于是这条用例换成 timeFill —— 它是最后一个还产不出来的能力。
        // 留着一条「声明 unsupported 的能力，校验器会挡在生成器之前」的用例
        // 本身仍然有意义，只是那个能力换了一个。
        for (Dialect d : List.of(new MySqlDialect(), new MaxComputeDialect())) {
            assertEquals(CapabilitySupport.UNSUPPORTED,
                    d.engineSpec().support(Capability.TIME_FILL), d.family());

            ModelSpec model = modelFor(d, false);
            ValidationResult r = new QueryValidator(new ModelRegistry().with(model))
                    .validate(M.readTree("""
                        { "model": "hotel_trade",
                          "select": [ { "kind": "dimension", "field": "order_time",
                                        "granularity": "day",
                                        "fill": { "mode": "zero", "range": "queryBounds" },
                                        "as": "ds" } ],
                          "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                        """));
            assertFalse(r.valid(), d.family());
            assertEquals("CAPABILITY_NOT_SUPPORTED", r.violations().get(0).code());
        }
    }

    @Test
    void emulatedCapabilityProducesAWarningAndStillBuilds() throws Exception {
        Dialect mysql = new MySqlDialect();
        ModelSpec model = modelFor(mysql, false);
        ValidationResult r = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree("""
                    { "model": "hotel_trade",
                      "select": [ { "kind": "measure", "measure": "gmv", "as": "g" } ],
                      "orderBy": [ { "ref": "g", "direction": "desc", "nulls": "last" } ],
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """));
        assertTrue(r.valid());
        assertEquals(1, r.warnings().size());
        assertEquals("CAPABILITY_EMULATED", r.warnings().get(0).code());

        // 告警之后照样能生成 —— emulated 的含义是「能跑，但换了实现方式」
        SqlStatement s = new SqlBuilder(mysql).build(r.query(), model);
        assertTrue(s.sql().contains("ISNULL(`g`) ASC"), s.sql());
    }

    // ------------------------------------------------- 相对时间求值语义

    @Test
    void monthArithmeticClampsPerSpec() {
        // docs/semantics.md §1.4：先按年月进位，再把日钳位到目标月最后一天
        ZonedDateTime base = ZonedDateTime.of(2026, 3, 31, 0, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        assertEquals(LocalDate.of(2026, 2, 28),
                RelativeTimeEvaluator.applyDuration(base, "-P1M").toLocalDate());

        ZonedDateTime leap = ZonedDateTime.of(2024, 3, 31, 0, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        assertEquals(LocalDate.of(2024, 2, 29),
                RelativeTimeEvaluator.applyDuration(leap, "-P1M").toLocalDate());
    }

    @Test
    void p1yEqualsP12mButNotP365d() {
        ZonedDateTime feb29 = ZonedDateTime.of(2024, 2, 29, 0, 0, 0, 0, ZoneId.of("UTC"));
        LocalDate y = RelativeTimeEvaluator.applyDuration(feb29, "-P1Y").toLocalDate();
        LocalDate m = RelativeTimeEvaluator.applyDuration(feb29, "-P12M").toLocalDate();
        LocalDate d = RelativeTimeEvaluator.applyDuration(feb29, "-P365D").toLocalDate();

        assertEquals(y, m, "P1Y 与 P12M 必须等价");
        assertEquals(LocalDate.of(2023, 2, 28), y);
        assertNotEquals(y, d, "P365D 是绝对天数，不做钳位");
        assertEquals(LocalDate.of(2023, 3, 1), d);
    }

    @Test
    void mixedDurationAppliesLargestUnitFirst() {
        // docs/semantics.md §1.5：2026-01-31 + P1M15D = (钳到 02-28) + 15D = 03-15
        ZonedDateTime jan31 = ZonedDateTime.of(2026, 1, 31, 0, 0, 0, 0, ZoneId.of("UTC"));
        assertEquals(LocalDate.of(2026, 3, 15),
                RelativeTimeEvaluator.applyDuration(jan31, "P1M15D").toLocalDate());
        // 顺序反过来会得到 03-17 —— 所以顺序必须写死
        assertNotEquals(LocalDate.of(2026, 3, 17),
                RelativeTimeEvaluator.applyDuration(jan31, "P1M15D").toLocalDate());
    }

    @Test
    void relativeLiteralIsEvaluatedInLocalCalendar() throws Exception {
        Dialect mc = new MaxComputeDialect();
        ModelSpec model = modelFor(mc, true);
        Query q = parse(model, """
            { "model": "hotel_trade_part",
              "select": [ { "kind": "dimension", "field": "city", "as": "c" } ],
              "where": { "type": "gte", "field": "order_time",
                         "value": { "t": "relative", "v": "-P7D", "anchor": "today",
                                    "tz": "Asia/Shanghai" } },
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """);
        SqlStatement s = new SqlBuilder(mc).build(q, model);

        String expected = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(7)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        assertEquals(List.of(expected), s.parameters(),
                "相对时间应在 tz 的本地日历上求值，并按分区格式落库");
    }
}
