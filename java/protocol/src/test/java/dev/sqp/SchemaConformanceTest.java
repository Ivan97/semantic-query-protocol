package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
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
 * JSON Schema 契约测试。
 *
 * <p>README 宣称「schema 即契约」—— 这组测试让它名副其实：schema 不是文档摆设，
 * 而是一组可执行断言，且必须与读取器的结构性裁决<b>完全一致</b>。
 */
class SchemaConformanceTest {

    private static final ObjectMapper M = new ObjectMapper();

    /**
     * schema 能表达的结构性错误码。
     *
     * <p>{@code TIMEZONE_UNKNOWN} 需要运行时的时区库，JSON Schema 表达不了 —— 如实排除。
     */
    private static final Set<String> SCHEMA_EXPRESSIBLE = Set.of(
            "UNKNOWN_FIELD", "PREDICATE_TYPE_MISSING", "PREDICATE_TYPE_UNKNOWN",
            "NOT_MISSING_OPERAND", "BETWEEN_BOUND_MISSING", "LITERAL_MALFORMED",
            "PROJECTION_KIND_MISSING", "ENUM_VALUE_UNKNOWN", "DURATION_MALFORMED",
            // granularity 与 datePart 互斥 —— JSON Schema 用 not/required 就能表达，
            // 所以它必须两层都拒，不能只有校验器拒
            "ANCHOR_UNKNOWN", "DATE_PART_WITH_GRANULARITY");

    private static final String[] CASE_FILES = {
            "cases.json", "capability-cases.json", "partition-cases.json", "hint-cases.json"};

    private static Path root() {
        for (String c : new String[]{"..", ".", "../.."}) {
            if (Files.isDirectory(Path.of(c, "conformance"))) return Path.of(c);
        }
        throw new IllegalStateException("project root not found");
    }

    private static JsonSchema schema(String name) throws Exception {
        JsonSchemaFactory f = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        return f.getSchema(Files.newInputStream(root().resolve("schema").resolve(name)));
    }

    private static QueryValidator validator() throws Exception {
        ModelRegistry reg = new ModelRegistry();
        try (var s = Files.list(root().resolve("conformance"))) {
            for (Path p : s.filter(p -> p.getFileName().toString().startsWith("model."))
                           .sorted().toList()) {
                reg = reg.with(ModelSpecReader.fromPath(p));
            }
        }
        return new QueryValidator(reg);
    }

    record Q(String id, JsonNode query) {
        @Override public String toString() { return id; }
    }

    static Stream<Q> queries() throws Exception {
        List<Q> out = new ArrayList<>();
        for (String f : CASE_FILES) {
            JsonNode root = M.readTree(Files.newInputStream(root().resolve("conformance").resolve(f)));
            for (JsonNode c : root.get("cases")) {
                out.add(new Q(f + ":" + c.get("name").asText(), c.get("query")));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void schemaAgreesWithReader(Q q) throws Exception {
        // schema 的结构裁决必须与读取器完全一致 —— 一边接受另一边拒绝就是漂移。
        boolean schemaOk = schema("query.schema.json").validate(q.query()).isEmpty();

        ValidationResult r = validator().validate(q.query());
        boolean readerShapeBad = false;
        for (Violation v : r.violations()) {
            if (SCHEMA_EXPRESSIBLE.contains(v.code())) { readerShapeBad = true; break; }
        }
        assertNotEquals(schemaOk, readerShapeBad,
                () -> "schemaOk=" + schemaOk + " 但读取器结构性错误=" + r.violations());
    }

    @Test
    void shippedModelsMatchModelSchema() throws Exception {
        JsonSchema ms = schema("model.schema.json");
        try (var s = Files.list(root().resolve("conformance"))) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("model."))
                           .sorted().toList()) {
                var errors = ms.validate(M.readTree(Files.newInputStream(p)));
                assertTrue(errors.isEmpty(), () -> p.getFileName() + " -> " + errors);
            }
        }
    }

    @Test
    void schemaIsLoadBearing() throws Exception {
        // 反向确认：schema 真的会拒绝形状错误的请求，不是永远返回 True。
        JsonSchema qs = schema("query.schema.json");
        String[] bad = {
            "{\"model\":\"m\",\"select\":[],\"nope\":1}",
            "{\"model\":\"m\",\"select\":[{\"kind\":\"wat\",\"field\":\"x\"}]}",
            "{\"model\":\"m\",\"select\":[],\"where\":{\"field\":\"x\"}}",
            "{\"model\":\"m\",\"select\":[],\"where\":{\"type\":\"matches\",\"field\":\"x\"}}",
            "{\"model\":\"m\",\"select\":[],\"where\":{\"type\":\"not\"}}",
            "{\"model\":\"m\",\"select\":[],\"where\":{\"type\":\"between\",\"field\":\"x\",\"lower\":null}}",
            "{\"model\":\"m\",\"select\":[{\"kind\":\"dimension\",\"field\":\"d\",\"granularity\":\"fortnight\"}]}",
        };
        for (String s : bad) {
            assertFalse(qs.validate(M.readTree(s)).isEmpty(), s);
        }
    }
}
