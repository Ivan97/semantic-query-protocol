package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.json.QueryWriter;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.model.Query;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 规范形式 writer。
 *
 * <p>协议此前只有读没有写 —— 于是「读取器与 AST 是无损的」这句话
 * 从来没被证明过，只是没人去证伪。
 *
 * <p>判据不是新编的：紧凑绑定脱糖出来的规范形式（{@code compact-cases.json}
 * 里的 {@code canonical}）必须是这个 writer 的<b>不动点</b>。那 12 条向量
 * 早就在，两个语言也早就对着它们跑绿 —— 拿它当判据，等于让 writer 和
 * 已经立住的那份契约对齐，而不是自己发明一个「规范」。
 */
class QueryWriterTest {

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * 数值感知的比较器。
     *
     * <p>Jackson 的 {@code JsonNode.equals} 区分数值节点的具体类型：
     * {@code IntNode(50)} 与 {@code LongNode(50)} 不相等。协议里 int 就是 int64，
     * 两者序列化出的 JSON 文本完全一致 —— 夹具的实现细节，不是协议差异。
     * 与 {@code CompactConformanceTest} 用的是同一条。
     */
    private static final java.util.Comparator<JsonNode> NUMERIC_AWARE = (a, b) -> {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue());
        return a.equals(b) ? 0 : 1;
    };

    private static void assertJsonEquals(JsonNode expected, JsonNode actual, String what) {
        assertTrue(expected.equals(NUMERIC_AWARE, actual),
                () -> what + "\n  期望: " + expected + "\n  实际: " + actual);
    }

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            if (Files.isDirectory(Path.of(c))) return Path.of(c);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static QueryValidator validator() throws Exception {
        ModelRegistry reg = new ModelRegistry();
        try (var s = Files.list(conformanceDir())) {
            for (Path p : s.filter(p -> p.getFileName().toString().startsWith("model."))
                           .sorted().toList()) {
                reg = reg.with(ModelSpecReader.fromPath(p));
            }
        }
        return new QueryValidator(reg);
    }

    record Case(String name, JsonNode canonical) {
        @Override public String toString() { return name; }
    }

    /** compact-cases 里所有脱糖成功的用例，其 canonical 即 writer 的期望产出。 */
    static Stream<Case> canonicalVectors() throws Exception {
        JsonNode root = M.readTree(
                Files.newInputStream(conformanceDir().resolve("compact-cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            JsonNode exp = c.get("expect");
            if (exp.path("valid").asBoolean() && exp.has("canonical")) {
                out.add(new Case(c.get("name").asText(), exp.get("canonical")));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("canonicalVectors")
    void writerIsAFixedPointOfTheCanonicalForm(Case c) throws Exception {
        ValidationResult vr = validator().validate(c.canonical());
        assertTrue(vr.valid(), () -> c.name() + " 的 canonical 没通过校验: " + vr.violations());

        JsonNode written = QueryWriter.write(vr.query());
        assertJsonEquals(c.canonical(), written,
                "写回的规范形式与紧凑绑定脱糖出来的不一致: " + c.name());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void readThenWriteThenReadYieldsTheSameQuery(Case c) throws Exception {
        // 无损性：写出来再读回去，AST 必须一模一样。
        // 这是 writer 最基本的义务，也是「读取器无损」这句话的证据
        ValidationResult first = validator().validate(c.canonical());
        assertTrue(first.valid(), () -> c.name() + ": " + first.violations());

        JsonNode written = QueryWriter.write(first.query());
        ValidationResult second = validator().validate(written);
        assertTrue(second.valid(),
                () -> c.name() + " 写出来的 JSON 自己没通过校验: " + second.violations());
        assertEquals(first.query(), second.query(), () -> "round-trip 之后 AST 变了: " + c.name());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void writingIsIdempotent(Case c) throws Exception {
        // 幂等：写第二遍必须逐字节相同。不幂等就意味着指纹会漂
        ValidationResult first = validator().validate(c.canonical());
        assertTrue(first.valid());
        JsonNode once = QueryWriter.write(first.query());
        JsonNode twice = QueryWriter.write(validator().validate(once).query());
        assertJsonEquals(once, twice, "写两遍不一致: " + c.name());
    }

    /** cases.json 里所有合法的查询 —— round-trip 的样本比 12 条宽得多。 */
    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            if (c.get("expect").path("valid").asBoolean()) {
                out.add(new Case(c.get("name").asText(), c.get("query")));
            }
        }
        return out.stream();
    }

    @Test
    void keyOrderDoesNotDependOnHowTheCallerWroteIt() throws Exception {
        // 指纹要靠这条：同一个查询换个键序写，规范形式必须逐字节相同。
        // 否则「确定性指纹」就成了「调用方怎么敲键盘的指纹」
        String a = """
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "c" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """;
        String b = """
            { "context": { "purpose": "p", "actor": "a", "tenant": "t" },
              "select": [ { "as": "c", "field": "city", "kind": "dimension" } ],
              "model": "hotel_trade" }
            """;
        QueryValidator v = validator();
        String wa = QueryWriter.canonicalString(v.validate(M.readTree(a)).query());
        String wb = QueryWriter.canonicalString(v.validate(M.readTree(b)).query());
        assertEquals(wa, wb, "键序不同的同一个查询，规范形式必须相同");
    }

    @Test
    void hintOrderDoesNotLeakIntoTheCanonicalForm() throws Exception {
        // hints 是 Map。迭代顺序不该泄漏成指纹的一部分。
        // 用 hotel_trade_mc —— hints 走白名单，模型不声明引擎画像就一个都不许传
        String a = """
            { "model": "hotel_trade_mc",
              "select": [ { "kind": "measure", "measure": "gmv", "as": "g" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" },
              "options": { "hints": { "splitSize": 256, "priority": 3 } } }
            """;
        String b = a.replace("\"splitSize\": 256, \"priority\": 3",
                             "\"priority\": 3, \"splitSize\": 256");
        QueryValidator v = validator();
        ValidationResult ra = v.validate(M.readTree(a));
        assertTrue(ra.valid(), () -> "用例本身没过校验: " + ra.violations());
        Query qa = ra.query();
        Query qb = v.validate(M.readTree(b)).query();
        assertEquals(QueryWriter.canonicalString(qa), QueryWriter.canonicalString(qb));
        assertTrue(QueryWriter.canonicalString(qa).indexOf("priority")
                   < QueryWriter.canonicalString(qa).indexOf("splitSize"),
                "hints 应按名字排序，与调用方的书写顺序无关");
    }

    @Test
    void unboundedBetweenKeepsBothKeys() throws Exception {
        // 「键缺失」与「显式无界」在协议里是两件事。writer 不能把它们压成一件 ——
        // 压掉之后写出来的查询语义就变了，而且变得静默
        String json = """
            { "model": "hotel_trade",
              "select": [ { "kind": "measure", "measure": "gmv", "as": "g" } ],
              "where": { "type": "between", "field": "gmv",
                         "lower": { "t": "decimal", "v": "100" }, "upper": null,
                         "lowerInclusive": true, "upperInclusive": false },
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """;
        ValidationResult vr = validator().validate(M.readTree(json));
        assertTrue(vr.valid(), () -> vr.violations().toString());
        ObjectNode w = QueryWriter.write(vr.query());
        JsonNode where = w.get("where");
        assertTrue(where.has("upper"), "显式无界必须写出 upper 键");
        assertTrue(where.get("upper").isNull(), "显式无界写成 null");
        assertTrue(where.has("lowerInclusive") && where.has("upperInclusive"),
                "包含性两个键都要写 —— 没写和写 false 在协议里同义，指纹不能依赖调用方写没写");
    }
}
