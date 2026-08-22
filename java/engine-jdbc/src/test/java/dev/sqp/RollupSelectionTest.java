package dev.sqp;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.*;
import dev.sqp.model.Agg;
import dev.sqp.model.Query;
import dev.sqp.sql.MySqlDialect;
import dev.sqp.sql.SqlBuilder;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 选表：<b>用没用预聚合表、用的哪一张</b>。
 *
 * <h2>为什么这一层必须用字符串断言</h2>
 *
 * <p>预聚合表<b>选对</b>的时候，结果和明细表逐字相同 —— 那正是它对的意思。
 * 于是执行用例证明不了「用了预聚合」，它只证明<b>数字对</b>。
 *
 * <p>两层各管一半，缺一不可：
 *
 * <table border="1">
 *   <caption>测试分层</caption>
 *   <tr><th>层</th><th>证明什么</th><th>漏了会怎样</th></tr>
 *   <tr><td>这里（SQL 字符串）</td><td>选中了 / 没选中，用的哪张表</td>
 *       <td>选表整个失效也全绿 —— 因为答案照样对，只是慢</td></tr>
 *   <tr><td>{@code JdbcExecutionTest} 的 {@code rollup/*}</td><td>数字对</td>
 *       <td>选错表也全绿 —— 因为 SQL 长得像那么回事</td></tr>
 * </table>
 */
class RollupSelectionTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelSpec agg() throws Exception {
        return ModelSpecReader.fromPath(conformanceDir().resolve("model.hotel_trade_agg.json"));
    }

    private static Query parse(ModelSpec model, String json) throws Exception {
        ValidationResult r = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree(json));
        assertTrue(r.valid(), () -> "用例里的查询没通过校验: " + r.violations());
        return r.query();
    }

    private static String sql(ModelSpec model, String json) throws Exception {
        return new SqlBuilder(new MySqlDialect()).build(parse(model, json), model).sql();
    }

    private static String q(String select, String where) {
        return "{ \"model\": \"hotel_trade_agg\", \"select\": [" + select + "]"
                + (where == null ? "" : ", \"where\": " + where)
                + ", \"context\": {\"tenant\":\"t\",\"actor\":\"a\",\"purpose\":\"p\"} }";
    }

    private static final String CITY = "{\"kind\":\"dimension\",\"field\":\"city\",\"as\":\"c\"}";
    private static final String GMV  = "{\"kind\":\"measure\",\"measure\":\"gmv\",\"as\":\"g\"}";

    // ------------------------------------------------------------------ 选中

    @Test
    void aCoveredQueryHitsTheRollupTable() throws Exception {
        String s = sql(agg(), q(CITY + "," + GMV, null));
        assertTrue(s.contains("`hotel_trade_city_1d`"), s);
        assertFalse(s.contains("`hotel_trade`"), "选中预聚合表之后不该还引用基表：\n" + s);
        assertTrue(s.contains("SUM(`gmv_sum`)"), "度量列要换成预聚合列：\n" + s);
    }

    /**
     * {@code count} 的上卷是 <b>{@code SUM}</b>，不是再 {@code COUNT} 一次。
     *
     * <p>「上卷算子等于原算子」这个想当然的写法就在这一个值上翻车：
     * 再 COUNT 一次数的是<b>组数</b>（8），不是行数（10）。
     */
    @Test
    void countRollsUpAsSumNotAsCount() throws Exception {
        String s = sql(agg(), q("{\"kind\":\"measure\",\"measure\":\"gmv\","
                + "\"agg\":\"count\",\"as\":\"n\"}", null));
        assertTrue(s.contains("SUM(`gmv_count`)"), "count 的上卷必须是 SUM：\n" + s);
        assertFalse(s.contains("COUNT("), "再 COUNT 一次数的是组数不是行数：\n" + s);
    }

    @Test
    void maxRollsUpAsMax() throws Exception {
        String s = sql(agg(), q(CITY + ",{\"kind\":\"measure\",\"measure\":\"gmv\","
                + "\"agg\":\"max\",\"as\":\"m\"}", null));
        assertTrue(s.contains("MAX(`gmv_max`)"), s);
        assertTrue(s.contains("`hotel_trade_city_1d`"), s);
    }

    /** 按月分组仍然走预聚合表 —— 它按天存，而月比天粗。 */
    @Test
    void aCoarserGranularityStillHitsTheRollup() throws Exception {
        String s = sql(agg(), q("{\"kind\":\"dimension\",\"field\":\"order_time\","
                + "\"granularity\":\"month\",\"as\":\"m\"}," + GMV, null));
        assertTrue(s.contains("`hotel_trade_city_1d`"), s);
        assertTrue(s.contains("`order_time`"), "截断作用在预聚合表自己的列上：\n" + s);
    }

    // ------------------------------------------------------------------ 不选

    /**
     * 谓词落在<b>被汇总掉的维度</b>上 —— 那张表已经把各渠道加在一起了。
     *
     * <p>用了会得到北京 3000 而不是 1800，<b>而 3000 看着完全合理</b>。
     */
    @Test
    void aFilterOnARolledUpDimensionFallsBackToDetail() throws Exception {
        String s = sql(agg(), q(CITY + "," + GMV,
                "{\"type\":\"eq\",\"field\":\"channel\",\"value\":{\"t\":\"string\",\"v\":\"app\"}}"));
        assertTrue(s.contains("`hotel_trade`"), "channel 不在 grain 里，必须退回明细表：\n" + s);
        assertFalse(s.contains("hotel_trade_city_1d"), s);
        assertTrue(s.contains("SUM(`gmv`)"), s);
    }

    @Test
    void groupingByARolledUpDimensionFallsBackToDetail() throws Exception {
        String s = sql(agg(), q("{\"kind\":\"dimension\",\"field\":\"channel\",\"as\":\"ch\"},"
                + GMV, null));
        assertFalse(s.contains("hotel_trade_city_1d"), s);
    }

    @Test
    void avgAndCountDistinctFallBackToDetail() throws Exception {
        for (String a : new String[]{"avg", "countDistinct"}) {
            String s = sql(agg(), q(CITY + ",{\"kind\":\"measure\",\"measure\":\"gmv\","
                    + "\"agg\":\"" + a + "\",\"as\":\"x\"}", null));
            assertFalse(s.contains("hotel_trade_city_1d"),
                    a + " 上卷不了，必须退回明细表：\n" + s);
        }
    }

    /** 过滤度量（{@code SUM(CASE WHEN ...)}）要的是<b>行级</b>的 gmv，预聚合表里没有。 */
    @Test
    void aFilteredMeasureFallsBackToDetail() throws Exception {
        String s = sql(agg(), q(CITY + ",{\"kind\":\"measure\",\"measure\":\"gmv\",\"as\":\"g\","
                + "\"where\":{\"type\":\"eq\",\"field\":\"city\","
                + "\"value\":{\"t\":\"string\",\"v\":\"北京\"}}}", null));
        assertFalse(s.contains("hotel_trade_city_1d"), s);
        assertTrue(s.contains("CASE WHEN"), s);
    }

    /** 谓词里出现度量 —— 说不清是行级还是聚合级，保守拒绝。 */
    @Test
    void aMeasurePredicateFallsBackToDetail() throws Exception {
        String s = sql(agg(), q(CITY + "," + GMV,
                "{\"type\":\"gt\",\"field\":\"gmv\",\"value\":{\"t\":\"int\",\"v\":100}}"));
        assertFalse(s.contains("hotel_trade_city_1d"), s);
    }

    // ------------------------------------------------------ 绕过 lint 的模型

    /**
     * 一张<b>声明了上卷不了的聚合</b>的预聚合表，选表这一层也要拒。
     *
     * <p>lint 已经会拒这种模型（{@code MODEL_ROLLUP_AGG_NOT_ROLLABLE}），
     * 所以这一层是<b>第二道</b>。它守的是「模型绕过 lint 装进来」的情形 ——
     * 与 {@code SqlBuilder} 对 {@code relation.kind == null} 大声报错同一条：
     * <b>装载期的检查不能是唯一的一道</b>。
     *
     * <p>这里直接在代码里造模型，不走 JSON —— 因为走 JSON 就会被 lint 拦下，
     * 那样这条用例考的是 lint，不是选表。
     */
    @Test
    void aRollupDeclaringANonRollableAggIsStillRefused() throws Exception {
        ModelSpec base = agg();
        Rollup bad = new Rollup("hotel_trade_city_1d", List.of("city"),
                List.of(new RollupMeasure("gmv", Agg.AVG, "gmv_avg")));
        ModelSpec model = withRollups(base, List.of(bad));

        String s = new SqlBuilder(new MySqlDialect())
                .build(parse(model, q(CITY + ",{\"kind\":\"measure\",\"measure\":\"gmv\","
                        + "\"agg\":\"avg\",\"as\":\"a\"}", null)), model).sql();
        assertFalse(s.contains("hotel_trade_city_1d"),
                "avg 声明在预聚合表上也不该被用 —— 对平均再平均不是总体平均：\n" + s);
    }

    /**
     * 两张都能用时取<b>最粗</b>的那一张，而且这个选择是<b>确定的</b>。
     *
     * <p>不确定的选表意味着同一条查询在两次运行里生成不同的 SQL ——
     * 缓存、审计、字符串断言全部失去意义。
     */
    @Test
    void theCoarsestUsableRollupWins() throws Exception {
        ModelSpec base = agg();
        Rollup wide = new Rollup("by_city_day", List.of("city", "order_time"),
                List.of(new RollupMeasure("gmv", Agg.SUM, "gmv_sum")));
        Rollup narrow = new Rollup("by_city", List.of("city"),
                List.of(new RollupMeasure("gmv", Agg.SUM, "gmv_sum")));

        // 声明顺序两种都试：结果必须一样，否则选的是「碰巧排在前面的那个」
        for (List<Rollup> order : List.of(List.of(wide, narrow), List.of(narrow, wide))) {
            ModelSpec model = withRollups(base, order);
            String s = new SqlBuilder(new MySqlDialect())
                    .build(parse(model, q(CITY + "," + GMV, null)), model).sql();
            assertTrue(s.contains("`by_city`"), "该选最粗的那张：\n" + s);
            assertFalse(s.contains("by_city_day"), s);
        }
    }

    /** 一张表答不了（缺列）就换下一张，不是「第一张不行就放弃」。 */
    @Test
    void anUnusableRollupDoesNotBlockAUsableOne() throws Exception {
        ModelSpec base = agg();
        Rollup useless = new Rollup("by_city", List.of("city"),
                List.of(new RollupMeasure("book_quantity", Agg.SUM, "qty_sum")));
        Rollup good = new Rollup("by_city_day", List.of("city", "order_time"),
                List.of(new RollupMeasure("gmv", Agg.SUM, "gmv_sum")));
        ModelSpec model = withRollups(base, List.of(useless, good));

        String s = new SqlBuilder(new MySqlDialect())
                .build(parse(model, q(CITY + "," + GMV, null)), model).sql();
        assertTrue(s.contains("`by_city_day`"), s);
    }

    private static ModelSpec withRollups(ModelSpec m, List<Rollup> rollups) {
        PhysicalBinding p = m.physical();
        return new ModelSpec(m.name(), m.displayName(), m.fields(), m.operators(), m.limits(),
                m.rowFilter(), m.engine(), m.weekStart(),
                new PhysicalBinding(p.table(), p.partitionKeys(), p.alias(),
                        p.relations(), rollups),
                m.grain(), m.comparePolicy());
    }
}
