package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.validate.ValidationResult;
import dev.sqp.validate.ValidationWarning;
import dev.sqp.validate.Violation;
import dev.sqp.validate.QueryValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨语言一致性套件。
 *
 * <p>同一份 conformance/cases.json 同时驱动 Java 与 Python 两个校验器，
 * 两者必须对每条用例给出完全相同的 (code, target) 集合。
 *
 * <p>这才是「schema 即契约」的实际含义：契约不是文档里的一段描述，
 * 而是一组任何实现都必须通过的可执行断言。
 */
class ConformanceTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ directory not found from " + Path.of("").toAbsolutePath());
    }

    /** 注册全部 fixture —— 用例自己在 query.model 里指定用哪个。 */
    private static QueryValidator validator() throws Exception {
        ModelRegistry reg = new ModelRegistry();
        try (var s = java.nio.file.Files.list(conformanceDir())) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("model."))
                           .sorted().toList()) {
                reg = reg.with(ModelSpecReader.fromPath(p));
            }
        }
        return new QueryValidator(reg);
    }

    record Case(String name, JsonNode query, boolean expectValid,
                List<String> expected, List<String> expectedWarnings) {
        @Override public String toString() { return name; }
    }

    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            JsonNode exp = c.get("expect");
            List<String> want = new ArrayList<>();
            if (exp.has("violations")) {
                for (JsonNode vio : exp.get("violations")) {
                    want.add(vio.get("code").asText() + " @ " + vio.get("target").asText());
                }
            }
            Collections.sort(want);
            List<String> wantWarnings = new ArrayList<>();
            if (exp.has("warnings")) {
                for (JsonNode w : exp.get("warnings")) {
                    wantWarnings.add(w.get("code").asText() + " @ " + w.get("target").asText());
                }
            }
            Collections.sort(wantWarnings);
            out.add(new Case(c.get("name").asText(), c.get("query"),
                    exp.get("valid").asBoolean(), want, wantWarnings));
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

        assertEquals(c.expected(), got, "violation set mismatch for case: " + c.name());

        // 告警也逐条钉住。没写 expect.warnings 的用例断言【一条都没有】——
        // 只在写了的时候才比对，等于给「多冒出一条告警」开了后门
        List<String> gotWarnings = new ArrayList<>();
        for (ValidationWarning w : r.warnings()) gotWarnings.add(w.code() + " @ " + w.target());
        Collections.sort(gotWarnings);
        assertEquals(c.expectedWarnings(), gotWarnings,
                "warning set mismatch for case: " + c.name());
        assertEquals(c.expectValid(), r.valid(), "valid flag mismatch for case: " + c.name());

        if (r.valid()) {
            assertNotNull(r.query(), "a valid result must carry the parsed Query");
        }
    }

    @Test
    void everyViolationCarriesAJsonPointer() throws Exception {
        QueryValidator v = validator();
        for (Case c : cases().toList()) {
            for (Violation vi : v.validate(c.query()).violations()) {
                assertTrue(vi.target().isEmpty() || vi.target().startsWith("/"),
                        "target must be a JSON Pointer, got: " + vi.target());
                assertFalse(vi.message() == null || vi.message().isBlank(),
                        "every violation needs a human-readable message: " + vi.code());
            }
        }
    }

    @Test
    void defaultDenyIsTheDefault() throws Exception {
        // 协议的核心主张之一：字段能力未声明即拒绝。
        JsonNode q = M.readTree("""
            { "model": "hotel_trade",
              "select": [ { "kind": "dimension", "field": "city", "as": "c" } ],
              "where": { "type": "eq", "field": "audit_note", "value": { "t": "string", "v": "x" } },
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """);
        ValidationResult r = validator().validate(q);
        assertFalse(r.valid());
        assertEquals("FIELD_NOT_FILTERABLE", r.violations().get(0).code());
    }
}
