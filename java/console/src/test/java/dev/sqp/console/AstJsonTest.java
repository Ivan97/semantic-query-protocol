package dev.sqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.Query;
import dev.sqp.sql.MySqlDialect;
import dev.sqp.sql.SqlBuilder;
import dev.sqp.sql.SqlStatement;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AST 视图的断言。
 *
 * <p>重点只有一个：树上标的 {@code clause} 必须与 SqlBuilder 实际生成的子句一致。
 * 视图说 WHERE 而 SQL 里是 HAVING，是这个控制台最容易出、也最难被发现的错 ——
 * 因为两边各自看都「对」。
 */
class AstJsonTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../../conformance", "../conformance", "conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelSpec model() throws Exception {
        ModelSpec base = ModelSpecReader.fromPath(
                conformanceDir().resolve("model.hotel_trade.json"));
        return new ModelSpec(base.name(), base.displayName(), base.fields(), base.operators(),
                base.limits(), null, new MySqlDialect().engineSpec(),
                base.weekStart(), base.physical(), base.grain(), base.comparePolicy());
    }

    private static Query parse(ModelSpec model, String json) throws Exception {
        ValidationResult r = new QueryValidator(new ModelRegistry().with(model))
                .validate(M.readTree(json));
        assertTrue(r.valid(), () -> "用例本身没通过校验: " + r.violations());
        return r.query();
    }

    private static final String MIXED = """
        { "model": "hotel_trade",
          "select": [
            { "kind": "dimension", "field": "city", "as": "city" },
            { "kind": "measure", "measure": "gmv", "as": "total" } ],
          "where": { "type": "and", "operands": [
            { "type": "in", "field": "channel",
              "values": [ { "t": "string", "v": "app" } ] },
            { "type": "gte", "field": "gmv", "value": { "t": "decimal", "v": "500" } } ] },
          "page": { "limit": 10 },
          "context": { "tenant": "t", "actor": "a", "purpose": "test" } }
        """;

    /** 收集树上每个带 clause 的节点：pointer → clause。 */
    private static Map<String, String> clauses(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        walk(node, out);
        return out;
    }

    private static void walk(JsonNode n, Map<String, String> out) {
        if (n.hasNonNull("clause")) out.put(n.get("pointer").asText(), n.get("clause").asText());
        for (JsonNode c : n.path("children")) walk(c, out);
    }

    @Test
    void measurePredicateIsMarkedHavingAndDimensionPredicateWhere() throws Exception {
        ModelSpec model = model();
        JsonNode ast = AstJson.of(parse(model, MIXED), model);
        Map<String, String> byPointer = clauses(ast);

        assertEquals("WHERE", byPointer.get("/where/operands/0"), byPointer.toString());
        assertEquals("HAVING", byPointer.get("/where/operands/1"), byPointer.toString());
    }

    /**
     * 顶层 AND 是被拆分的容器，本身不属于任何子句。
     *
     * <p>给它标一个子句会误导：看树的人会以为整个 AND 落在同一处，
     * 而实际上它的两个分支去了不同的子句。
     */
    @Test
    void topLevelAndCarriesNoClause() throws Exception {
        ModelSpec model = model();
        JsonNode ast = AstJson.of(parse(model, MIXED), model);
        assertFalse(clauses(ast).containsKey("/where"), "顶层 AND 不该带 clause");
    }

    /** 树上的判定必须与真正生成的 SQL 对得上，否则这个视图就是在骗人。 */
    @Test
    void clauseMatchesGeneratedSql() throws Exception {
        ModelSpec model = model();
        Query q = parse(model, MIXED);
        SqlStatement stmt = new SqlBuilder(new MySqlDialect()).build(q, model);

        String sql = stmt.sql();
        int whereAt = sql.indexOf("WHERE");
        int havingAt = sql.indexOf("HAVING");
        assertTrue(whereAt >= 0 && havingAt > whereAt, sql);

        String whereClause = sql.substring(whereAt, havingAt);
        String havingClause = sql.substring(havingAt);

        // 维度条件在 WHERE 段，度量条件在 HAVING 段 —— 与树上标的一致
        assertTrue(whereClause.contains("`channel`"), sql);
        assertFalse(whereClause.contains("SUM("), sql);
        assertTrue(havingClause.contains("SUM(`gmv`)"), sql);

        Map<String, String> byPointer = clauses(AstJson.of(q, model));
        assertEquals("WHERE", byPointer.get("/where/operands/0"));
        assertEquals("HAVING", byPointer.get("/where/operands/1"));
    }

    /**
     * filtered measure 的内层条件既不是 WHERE 也不是 HAVING。
     *
     * <p>它作用在原始行上，被包进 {@code SUM(CASE WHEN ... END)}。
     * 标成 WHERE 会让人以为它能过滤掉行，而实际上那些行仍然参与分组。
     */
    @Test
    void filteredMeasureInnerPredicateIsMarkedCase() throws Exception {
        ModelSpec model = model();
        Query q = parse(model, """
            { "model": "hotel_trade",
              "select": [
                { "kind": "dimension", "field": "city", "as": "city" },
                { "kind": "measure", "measure": "gmv", "as": "gmv_app",
                  "where": { "type": "eq", "field": "channel",
                             "value": { "t": "string", "v": "app" } } } ],
              "page": { "limit": 10 },
              "context": { "tenant": "t", "actor": "a", "purpose": "test" } }
            """);

        Map<String, String> byPointer = clauses(AstJson.of(q, model));
        assertEquals("CASE", byPointer.get("/select/1/where"), byPointer.toString());
    }

    /**
     * pointer 必须与 violations[].target 落在同一个坐标系。
     *
     * <p>前端用同一套机制做「错误定位」和「点树反查控件」，两者对不上
     * 就会出现「报错高亮了 A、点树高亮了 B」。
     */
    @Test
    void pointersFollowCanonicalJsonStructure() throws Exception {
        ModelSpec model = model();
        JsonNode ast = AstJson.of(parse(model, MIXED), model);

        List<String> pointers = new ArrayList<>();
        collectPointers(ast, pointers);

        assertTrue(pointers.contains(""), pointers.toString());
        assertTrue(pointers.contains("/select"), pointers.toString());
        assertTrue(pointers.contains("/select/0"), pointers.toString());
        assertTrue(pointers.contains("/select/1"), pointers.toString());
        assertTrue(pointers.contains("/where"), pointers.toString());
        assertTrue(pointers.contains("/where/operands/0"), pointers.toString());
        assertTrue(pointers.contains("/where/operands/1"), pointers.toString());
        assertTrue(pointers.contains("/page"), pointers.toString());
        assertTrue(pointers.contains("/context"), pointers.toString());
    }

    private static void collectPointers(JsonNode n, List<String> out) {
        out.add(n.get("pointer").asText());
        for (JsonNode c : n.path("children")) collectPointers(c, out);
    }

    /** 别名不该改变语义：把 total 改回 gmv，子句归属必须一样。 */
    @Test
    void aliasDoesNotChangeClauseAssignment() throws Exception {
        ModelSpec model = model();
        Map<String, String> aliased = clauses(AstJson.of(parse(model, MIXED), model));
        Map<String, String> sameName = clauses(AstJson.of(
                parse(model, MIXED.replace("\"as\": \"total\"", "\"as\": \"gmv\"")), model));
        assertEquals(aliased, sameName);
    }
}
