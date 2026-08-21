package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.json.QueryReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.model.Predicate;
import dev.sqp.validate.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分区裁剪约束一致性套件。
 *
 * <p>在协议层挡住没带分区谓词的查询，而不是让它跑起来扫几个 PB。
 */
class PartitionConformanceTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static QueryValidator validator() throws Exception {
        Path cd = conformanceDir();
        return new QueryValidator(new ModelRegistry()
                .register(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade.json")))
                .register(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade_part.json"))));
    }

    record Case(String name, JsonNode query, boolean expectValid, List<String> expected) {
        @Override public String toString() { return name; }
    }

    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("partition-cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            JsonNode exp = c.get("expect");
            List<String> want = new ArrayList<>();
            if (exp.has("violations")) for (JsonNode v : exp.get("violations")) {
                want.add(v.get("code").asText() + " @ " + v.get("target").asText());
            }
            Collections.sort(want);
            out.add(new Case(c.get("name").asText(), c.get("query"),
                    exp.get("valid").asBoolean(), want));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void conforms(Case c) throws Exception {
        ValidationResult r = validator().validate(c.query());
        List<String> got = new ArrayList<>();
        for (Violation v : r.violations()) got.add(v.code() + " @ " + v.target());
        Collections.sort(got);
        assertEquals(c.expected(), got, "violations mismatch: " + c.name());
        assertEquals(c.expectValid(), r.valid(), "valid flag mismatch: " + c.name());
    }

    private static Predicate pred(String json) throws Exception {
        Violations v = new Violations();
        // QueryReader 的谓词入口是包私有的，这里通过完整 query 走一遍
        String q = "{\"model\":\"m\",\"select\":[],\"where\":" + json + "}";
        var query = new QueryReader(v).read(M.readTree(q));
        assertTrue(v.isEmpty(), "fixture 本身不合法: " + v.list());
        return query.where();
    }

    @Test
    void orRequiresAllBranchesToCover() throws Exception {
        // 最容易写错的一条：A OR B 里只有 A 带分区谓词，
        // 引擎仍然要扫 B 覆盖的全部分区。
        Predicate oneBranch = pred("""
            {"type":"or","operands":[
              {"type":"eq","field":"ds","value":{"t":"string","v":"20260820"}},
              {"type":"eq","field":"city","value":{"t":"string","v":"上海"}}]}""");
        Predicate bothBranches = pred("""
            {"type":"or","operands":[
              {"type":"eq","field":"ds","value":{"t":"string","v":"20260820"}},
              {"type":"eq","field":"ds","value":{"t":"string","v":"20260821"}}]}""");
        assertFalse(QueryValidator.covers(oneBranch, "ds"));
        assertTrue(QueryValidator.covers(bothBranches, "ds"));
    }

    @Test
    void andNeedsOnlyOneBranch() throws Exception {
        Predicate p = pred("""
            {"type":"and","operands":[
              {"type":"eq","field":"city","value":{"t":"string","v":"北京"}},
              {"type":"eq","field":"ds","value":{"t":"string","v":"20260820"}}]}""");
        assertTrue(QueryValidator.covers(p, "ds"));
    }

    @Test
    void negationNeverCovers() throws Exception {
        Predicate p = pred("""
            {"type":"not","operand":
              {"type":"eq","field":"ds","value":{"t":"string","v":"20260820"}}}""");
        assertFalse(QueryValidator.covers(p, "ds"));
    }

    @Test
    void nonPruningOperatorsDoNotCover() throws Exception {
        String[] preds = {
            "{\"type\":\"ne\",\"field\":\"ds\",\"value\":{\"t\":\"string\",\"v\":\"20260820\"}}",
            "{\"type\":\"notIn\",\"field\":\"ds\",\"values\":[{\"t\":\"string\",\"v\":\"20260820\"}]}",
            "{\"type\":\"isNotNull\",\"field\":\"ds\"}",
            "{\"type\":\"like\",\"field\":\"ds\",\"pattern\":\"2026%\",\"escape\":\"\\\\\"}",
        };
        for (String s : preds) assertFalse(QueryValidator.covers(pred(s), "ds"), s);
    }

    @Test
    void emptyAndDoesNotCover() throws Exception {
        // 空 and 恒真 —— 恒真意味着不限定任何分区。
        assertFalse(QueryValidator.covers(pred("{\"type\":\"and\",\"operands\":[]}"), "ds"));
    }
}
