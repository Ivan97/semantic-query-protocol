package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelLinter;
import dev.sqp.validate.ErrorCode;
import dev.sqp.validate.ValidationWarning;
import dev.sqp.validate.Violation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型定义 lint 一致性套件。
 *
 * <p>JSON Schema 管形状，lint 管语义 —— 那些形状合法、但配出来根本没法用的模型。
 */
class ModelLintTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    record Case(String name, JsonNode model, List<String> violations, List<String> warnings) {
        @Override public String toString() { return name; }
    }

    private static List<String> keys(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) for (JsonNode n : arr) {
            out.add(n.get("code").asText() + " @ " + n.get("target").asText());
        }
        Collections.sort(out);
        return out;
    }

    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("lint-cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            JsonNode exp = c.get("expect");
            out.add(new Case(c.get("name").asText(), c.get("model"),
                    keys(exp.get("violations")), keys(exp.get("warnings"))));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void conforms(Case c) {
        ModelLinter.Result r = ModelLinter.lint(ModelSpecReader.fromNode(c.model()));

        List<String> gotV = new ArrayList<>();
        for (Violation v : r.violations()) gotV.add(v.code() + " @ " + v.target());
        Collections.sort(gotV);

        List<String> gotW = new ArrayList<>();
        for (ValidationWarning w : r.warnings()) gotW.add(w.code() + " @ " + w.target());
        Collections.sort(gotW);

        assertEquals(c.violations(), gotV, "violations mismatch: " + c.name());
        assertEquals(c.warnings(), gotW, "warnings mismatch: " + c.name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"hotel_trade", "hotel_trade_mc", "hotel_trade_part"})
    void shippedModelsAreClean(String name) throws Exception {
        // 本仓库自带的模型必须 lint 干净 —— 用例夹具自己先立得住。
        ModelLinter.Result r = ModelLinter.lint(
                ModelSpecReader.fromPath(conformanceDir().resolve("model." + name + ".json")));
        assertTrue(r.ok(), () -> r.violations().toString());
    }

    @Test
    void unusablePartitionModelIsCaught() throws Exception {
        // 最有价值的一条：分区键指向不可过滤的字段 —— schema 挑不出毛病，
        // 但这个模型的每一次查询都会被拒绝。
        JsonNode m = M.readTree("""
            { "name": "trap",
              "fields": [ { "name": "ds", "kind": "dimension", "type": "date",
                            "filterable": false, "allowedOps": [] } ],
              "physical": { "partitionKeys": [ { "field": "ds", "required": true } ] } }
            """);
        ModelLinter.Result r = ModelLinter.lint(ModelSpecReader.fromNode(m));
        assertFalse(r.ok());
        assertEquals(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, r.violations().get(0).code());
        assertTrue(r.violations().get(0).message().contains("every query"));
    }
}
