package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.compact.CompactParser;
import dev.sqp.compact.CompactResult;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.Violation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 紧凑绑定（query string）一致性套件。
 *
 * <p>同一份 conformance/compact-cases.json 同时驱动 Java 与 Python，
 * 两者必须产出完全相同的规范形式，或完全相同的 (code, target) 集合。
 */
class CompactConformanceTest {

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * 数值感知的比较器。
     *
     * <p>Jackson 的 JsonNode.equals 区分数值节点的具体类型：IntNode(50) 与
     * LongNode(50) 不相等。而协议里 int 就是 int64，两者序列化出的 JSON 文本
     * 完全一致 —— 这是测试夹具的实现细节，不是协议差异，所以在比较层面消除它。
     */
    private static final Comparator<JsonNode> NUMERIC_AWARE = (a, b) -> {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue());
        return a.equals(b) ? 0 : 1;
    };

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelRegistry registry() throws Exception {
        return new ModelRegistry().register(
                ModelSpecReader.fromPath(conformanceDir().resolve("model.hotel_trade.json")));
    }

    private static CompactParser parser() throws Exception {
        return new CompactParser(registry());
    }

    record Case(String name, String queryString, boolean expectValid,
                JsonNode canonical, List<String> expected) {
        @Override public String toString() { return name; }
    }

    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("compact-cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            JsonNode exp = c.get("expect");
            List<String> want = new ArrayList<>();
            if (exp.has("violations")) {
                for (JsonNode v : exp.get("violations")) {
                    want.add(v.get("code").asText() + " @ " + v.get("target").asText());
                }
            }
            Collections.sort(want);
            out.add(new Case(c.get("name").asText(), c.get("queryString").asText(),
                    exp.get("valid").asBoolean(), exp.get("canonical"), want));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void conforms(Case c) throws Exception {
        CompactResult r = parser().parse("hotel_trade", c.queryString());

        List<String> got = new ArrayList<>();
        for (Violation v : r.violations()) got.add(v.code() + " @ " + v.target());
        Collections.sort(got);

        assertEquals(c.expected(), got, "violation set mismatch: " + c.name());
        assertEquals(c.expectValid(), r.valid(), "valid flag mismatch: " + c.name());
        if (c.expectValid()) {
            assertTrue(c.canonical().equals(NUMERIC_AWARE, r.canonical()),
                    "脱糖结果与期望的规范形式不一致: " + c.name()
                    + "\n  期望: " + c.canonical() + "\n  实际: " + r.canonical());
        }
    }

    @Test
    void desugaredQueryPassesTheCanonicalValidator() throws Exception {
        // 脱糖产物必须能通过规范形式校验器 —— 两种绑定共用同一套规则。
        QueryValidator validator = new QueryValidator(registry());
        CompactParser p = parser();
        for (Case c : cases().toList()) {
            if (!c.expectValid()) continue;
            CompactResult r = p.parse("hotel_trade", c.queryString());
            assertTrue(validator.validate(r.canonical()).valid(),
                    "desugared query failed canonical validation: " + c.name());
        }
    }

    @Test
    void errorsPointAtWhatTheUserActuallyWrote() throws Exception {
        // 紧凑形式的报错必须指向参数名，而不是脱糖后的 JSON Pointer。
        CompactResult r = parser().parse("hotel_trade",
                "select=city&mobile.op=like&mobile=138%25&mobile.escape=\\&tenant=t&actor=a&purpose=p");
        assertFalse(r.valid());
        Violation v = r.violations().get(0);
        assertEquals("OP_NOT_ALLOWED_ON_FIELD", v.code());
        assertEquals("mobile.op", v.target());
        assertFalse(v.target().contains("/"));
    }

    @Test
    void typeNeverGuessedFromLiteral() throws Exception {
        // ?seller_nick=0001 在 schema 声明为 string 时必须是字符串，不能变成数字 1。
        CompactResult r = parser().parse("hotel_trade",
                "select=seller_nick&seller_nick=0001&tenant=t&actor=a&purpose=p");
        assertTrue(r.valid());
        JsonNode lit = r.canonical().at("/where/value");
        assertEquals("string", lit.get("t").asText());
        assertEquals("0001", lit.get("v").asText());
    }

    @Test
    void compactIsAFunctionNotAHeuristic() throws Exception {
        // 确定性：同一输入重复解析必然产出同一结果。
        CompactParser p = parser();
        String qs = "select=seller_nick,gmv@avg&city=北京,上海&gmv=100..900"
                  + "&orderBy=gmv_avg:desc:last&limit=20&tenant=t&actor=a&purpose=p";
        JsonNode first = p.parse("hotel_trade", qs).canonical();
        for (int i = 0; i < 5; i++) {
            assertEquals(first, p.parse("hotel_trade", qs).canonical());   // 同实现内可用严格相等
        }
    }
}
