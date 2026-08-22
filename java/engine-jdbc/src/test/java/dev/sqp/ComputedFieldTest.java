package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.*;
import dev.sqp.sql.*;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计算字段：不依赖数据库的那一半。
 *
 * <p>执行用例（{@link JdbcExecutionTest} 里的 {@code computed/*}）证明 MySQL 与
 * Postgres 算得对。这里补上另外三块它证明不了的东西：
 * <ol>
 *   <li><b>MaxCompute 的翻译</b> —— 本仓库跑不了 ODPS，只能做字符串断言。
 *       字符串断言证明不了「算得对」，但至少能证明「没漏写、没写成别的函数」</li>
 *   <li><b>模型装载期的裁决</b> —— 装不上去的模型必须<b>在装载期</b>说清楚，
 *       而且要拿<b>真实方言</b>的画像来判，不是测试里现编的画像</li>
 *   <li><b>计算字段没有绕开协议</b> —— 原料列仍然是 {@code selectable:false}，
 *       计算出来的字段仍然受 {@code allowedOps} 管</li>
 * </ol>
 */
class ComputedFieldTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelSpec model(String name, Dialect d) throws Exception {
        ModelSpec b = ModelSpecReader.fromPath(conformanceDir().resolve("model." + name + ".json"));
        return new ModelSpec(b.name(), b.displayName(), b.fields(), b.operators(),
                b.limits(), b.rowFilter(), d.engineSpec(), b.weekStart(), b.physical(),
                b.grain(), b.comparePolicy());
    }

    // ------------------------------------------------------------ MaxCompute

    @Test
    void maxComputeTranslatesTheWholeNeutralSet() {
        // ODPS 跑不起来，这是这个方言仅有的覆盖。刻意逐个函数写死期望文本 ——
        // 漏一个、或者把 lower 写成 LOWER 而 MaxCompute 其实叫 TOLOWER，
        // 在没有执行用例的情况下没有别的东西能发现。
        Dialect mc = new MaxComputeDialect();

        // 直接打方言，不绕模型 —— 这里要断言的是翻译本身
        assertEquals("GET_JSON_OBJECT(`profile`, '$.a.b')",
                mc.function(dev.sqp.model.Fn.JSON_EXTRACT,
                        List.of(new FnArg("`profile`", null),
                                new FnArg("'$.a.b'", new dev.sqp.model.Literal.Str("$.a.b")))));
        assertEquals("CONCAT(`a`, `b`)",
                mc.function(dev.sqp.model.Fn.CONCAT,
                        List.of(new FnArg("`a`", null), new FnArg("`b`", null))));
        assertEquals("SUBSTR(`a`, 1, 3)",
                mc.function(dev.sqp.model.Fn.SUBSTRING,
                        List.of(new FnArg("`a`", null), new FnArg("1", null),
                                new FnArg("3", null))));
        // MaxCompute 叫 TOLOWER / TOUPPER —— 这就是「① 纯语法差异」那一类：
        // 调用方永远写 lower，名字的分歧在方言里消化掉
        assertEquals("TOLOWER(`a`)",
                mc.function(dev.sqp.model.Fn.LOWER, List.of(new FnArg("`a`", null))));
        assertEquals("TOUPPER(`a`)",
                mc.function(dev.sqp.model.Fn.UPPER, List.of(new FnArg("`a`", null))));
        assertEquals("COALESCE(`a`, `b`)",
                mc.function(dev.sqp.model.Fn.COALESCE,
                        List.of(new FnArg("`a`", null), new FnArg("`b`", null))));
        assertEquals("SPLIT_PART(`a`, ',', 2)",
                mc.function(dev.sqp.model.Fn.SPLIT_PART,
                        List.of(new FnArg("`a`", null),
                                new FnArg("','", new dev.sqp.model.Literal.Str(",")),
                                new FnArg("2", null))));
    }

    @Test
    void mySqlRefusesToTranslateWhatItDeclaresUnsupported() {
        // 画像说 unsupported，实现就必须真的翻译不出来。反过来（画像说不支持、
        // 实现却偷偷给了个近似写法）才是最坏的情况：模型被拒了，
        // 但如果有谁绕过 lint，跑出来的是一个语义不同的结果。
        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> new MySqlDialect().function(dev.sqp.model.Fn.SPLIT_PART,
                        List.of(new FnArg("`a`", null), new FnArg("','", null),
                                new FnArg("2", null))));
        assertTrue(ex.getMessage().contains("splitPart"), ex.getMessage());
    }

    // --------------------------------------------------------- 装载期的裁决

    @ParameterizedTest
    @ValueSource(strings = {"hotel_trade", "hotel_trade_part"})
    void shippedModelsLintCleanOnEveryEngineTheyActuallyRunOn(String name) throws Exception {
        // 执行用例只跑查询，不跑 lint —— 于是「模型在这个引擎上其实装不上去」
        // 这件事在执行用例里是看不见的。这一条把它补上。
        for (Dialect d : List.of(new MySqlDialect(), new PostgresDialect())) {
            ModelLinter.Result r = ModelLinter.lint(model(name, d));
            assertTrue(r.ok(), () -> name + " 在 " + d.family() + " 上 lint 不干净: "
                    + r.violations());
        }
    }

    @Test
    void hotelTradeIsEngineBoundAndSaysSoOnMaxCompute() throws Exception {
        // tag_count 用了逐方言绑定，只写了 mysql 与 postgres。
        // 这个模型因此【真的】装不到 maxcompute 上 —— 而这正是逃生口的代价，
        // 它必须在装载期被说出来，不能等到查询时报「函数不存在」。
        ModelLinter.Result r = ModelLinter.lint(model("hotel_trade", new MaxComputeDialect()));
        assertFalse(r.ok(), "带 mysql/postgres 绑定的模型不该在 maxcompute 上装载成功");
        assertEquals(1, r.violations().size(), () -> r.violations().toString());
        assertEquals(ErrorCode.MODEL_EXPR_BINDING_MISSING, r.violations().get(0).code());
        assertTrue(r.violations().get(0).message().contains("tag_count"),
                r.violations().get(0).message());
    }

    @Test
    void aFunctionOneEngineLacksIsRefusedThereAndAcceptedElsewhere() throws Exception {
        // 用【真实方言的画像】判，不是测试里现编的 —— 现编的画像只能证明
        // 「lint 会读画像」，证明不了「MySQL 真的没有 splitPart」。
        JsonNode node = M.readTree("""
            { "name": "geo",
              "fields": [
                { "name": "geo_point", "kind": "dimension", "type": "string",
                  "selectable": false, "filterable": false, "allowedOps": [] },
                { "name": "lat", "kind": "dimension", "type": "string",
                  "selectable": true, "filterable": true, "groupable": true,
                  "allowedOps": ["eq"],
                  "expr": { "fn": "splitPart", "args": [
                      { "field": "geo_point" },
                      { "const": { "t": "string", "v": "," } },
                      { "const": { "t": "int", "v": 2 } } ] } } ] }
            """);
        ModelSpec base = ModelSpecReader.fromNode(node);

        ModelLinter.Result onMySql = ModelLinter.lint(withEngine(base, new MySqlDialect()));
        assertFalse(onMySql.ok(), "MySQL 声明 splitPart unsupported，这个模型该被拒");
        assertEquals(ErrorCode.MODEL_FUNCTION_NOT_SUPPORTED, onMySql.violations().get(0).code());

        assertTrue(ModelLinter.lint(withEngine(base, new PostgresDialect())).ok(),
                "Postgres 原生支持 splitPart，同一份模型该装得上");
    }

    @Test
    void aNativeExprWithNoBindingForThisDialectFailsLoudlyInsteadOfEmittingBrokenSql()
            throws Exception {
        // lint 挡不住的唯一路径是「有人绕过 lint 直接装模型」。
        // 那时也必须是抛异常，不能是拼出一段引用了不存在的列的 SQL ——
        // 后者会跑成功（列名恰好存在的话）并给出一个错的结果。
        ModelSpec m = model("hotel_trade", new MaxComputeDialect());
        SqlBuilder b = new SqlBuilder(new MaxComputeDialect());
        ValidationResult vr = new QueryValidator(new ModelRegistry().with(m)).validate(
                M.readTree("""
                    { "model": "hotel_trade",
                      "select": [ { "kind": "dimension", "field": "tag_count", "as": "n" } ],
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """));
        assertTrue(vr.valid(), () -> vr.violations().toString());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> b.build(vr.query(), m));
        assertTrue(ex.getMessage().contains("tag_count"), ex.getMessage());
        assertTrue(ex.getMessage().contains("maxcompute"), ex.getMessage());
    }

    @Test
    void aTypoedFunctionNameFailsAtLoadTimeRatherThanBecomingABareColumn() {
        // 这是这一层最危险的失败模式：宽松处理会让 expr 变成 null，
        // 于是这个字段静默退化成同名裸列 —— 查出来是另一列的值，而且一路绿着。
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ModelSpecReader.fromNode(M.readTree("""
                    { "name": "m", "fields": [
                        { "name": "x", "kind": "dimension", "type": "string",
                          "expr": { "fn": "jsonExtractt",
                                    "args": [ { "field": "y" } ] } } ] }
                    """)));
        assertTrue(ex.getMessage().contains("jsonExtractt"), ex.getMessage());
        assertTrue(ex.getMessage().contains("closed"), ex.getMessage());
    }

    // ---------------------------------------------- 计算字段没有绕开协议

    @Test
    void theRawJsonColumnStaysUnreachable() throws Exception {
        // 计算字段拿 profile 当原料，但 profile 本身仍然 selectable:false ——
        // 「能算出来」不等于「能查原文」。这与 audit_note 是同一套路。
        ModelSpec m = model("hotel_trade", new MySqlDialect());
        QueryValidator v = new QueryValidator(new ModelRegistry().with(m));

        ValidationResult r = v.validate(M.readTree("""
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "profile", "as": "p" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """));
        assertFalse(r.valid());
        assertEquals(ErrorCode.FIELD_NOT_SELECTABLE, r.violations().get(0).code());

        // 过滤同样不行：allowedOps 为空 = 默认拒绝
        ValidationResult r2 = v.validate(M.readTree("""
            { "model": "hotel_trade",
              "select": [ { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
              "where": { "type": "eq", "field": "profile",
                         "value": { "t": "string", "v": "{}" } },
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """));
        assertFalse(r2.valid());
    }

    @Test
    void computedFieldsObeyAllowedOpsLikeAnyOtherField() throws Exception {
        // masked_mobile 声明 allowedOps: [] —— 能看，不能过滤。
        // 计算字段没有因为「它是算出来的」而获得任何额外能力。
        ModelSpec m = model("hotel_trade", new MySqlDialect());
        ValidationResult r = new QueryValidator(new ModelRegistry().with(m)).validate(
                M.readTree("""
                    { "model": "hotel_trade",
                      "select": [ { "kind": "measure", "measure": "gmv", "as": "gmv" } ],
                      "where": { "type": "eq", "field": "masked_mobile",
                                 "value": { "t": "string", "v": "138****0001" } },
                      "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                    """));
        assertFalse(r.valid());
        assertEquals(ErrorCode.FIELD_NOT_FILTERABLE, r.violations().get(0).code());
    }

    private static ModelSpec withEngine(ModelSpec m, Dialect d) {
        return new ModelSpec(m.name(), m.displayName(), m.fields(), m.operators(),
                m.limits(), m.rowFilter(), d.engineSpec(), m.weekStart(), m.physical(),
                m.grain(), m.comparePolicy());
    }
}
