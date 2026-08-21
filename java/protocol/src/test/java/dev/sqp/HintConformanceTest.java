package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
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
 * 执行提示白名单一致性套件。
 *
 * <p>未声明即拒绝 —— 绝不自由 KV 透传。
 */
class HintConformanceTest {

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
                .register(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade_mc.json"))));
    }

    record Case(String name, JsonNode query, boolean expectValid, List<String> expected) {
        @Override public String toString() { return name; }
    }

    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("hint-cases.json")));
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

    @Test
    void engineNativeNamesAreNeverAccepted() throws Exception {
        // 调用方代码绑死引擎，正是自由透传最大的代价。
        for (String native_ : new String[]{"odps.sql.mapper.split.size",
                                           "hive.exec.reducers.max",
                                           "presto.query.max-memory"}) {
            JsonNode q = M.readTree("""
                { "model": "hotel_trade_mc",
                  "select": [ { "kind": "dimension", "field": "city", "as": "c" } ],
                  "options": { "hints": { "%s": 1 } },
                  "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
                """.formatted(native_));
            ValidationResult r = validator().validate(q);
            assertFalse(r.valid(), native_);
            assertEquals(ErrorCode.HINT_NOT_DECLARED, r.violations().get(0).code());
        }
    }

    @Test
    void defaultIsAlwaysDenyEvenWithoutEngineProfile() throws Exception {
        // hint 的默认必须永远是拒绝，否则自由透传就从后门溜回来了。
        JsonNode q = M.readTree("""
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "c" } ],
              "options": { "hints": { "splitSize": 256 } },
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """);
        ValidationResult r = validator().validate(q);
        assertFalse(r.valid());
        assertEquals(ErrorCode.HINT_NOT_DECLARED, r.violations().get(0).code());
    }
}
