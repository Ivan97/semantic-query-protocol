package dev.sqp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.*;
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
 * 引擎能力三态一致性套件。
 *
 * <p>native 放行；emulated 放行并发 warning；unsupported 拒绝。
 * 没有第四种「静默降级」。
 */
class CapabilityConformanceTest {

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
        ModelRegistry reg = new ModelRegistry()
                .register(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade.json")))
                .register(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade_mc.json")));
        return new QueryValidator(reg);
    }

    record Case(String name, JsonNode query, boolean expectValid,
                List<String> violations, List<String> warnings) {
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
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("capability-cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            JsonNode exp = c.get("expect");
            out.add(new Case(c.get("name").asText(), c.get("query"),
                    exp.get("valid").asBoolean(),
                    keys(exp.get("violations")), keys(exp.get("warnings"))));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void conforms(Case c) throws Exception {
        ValidationResult r = validator().validate(c.query());

        List<String> gotV = new ArrayList<>();
        for (Violation v : r.violations()) gotV.add(v.code() + " @ " + v.target());
        Collections.sort(gotV);

        List<String> gotW = new ArrayList<>();
        for (ValidationWarning w : r.warnings()) gotW.add(w.code() + " @ " + w.target());
        Collections.sort(gotW);

        assertEquals(c.violations(), gotV, "violations mismatch: " + c.name());
        assertEquals(c.warnings(), gotW, "warnings mismatch: " + c.name());
        assertEquals(c.expectValid(), r.valid(), "valid flag mismatch: " + c.name());
    }

    @Test
    void undeclaredCapabilityDefaultsToUnsupported() throws Exception {
        // 默认拒绝：能力声明是「每个引擎写一次」的成本，
        // 漏声明导致的运行时失败却要每个调用方各痛一次。
        EngineSpec e = new EngineSpec("mysql", Map.of(Capability.OR_PREDICATE, CapabilitySupport.NATIVE));
        assertEquals(CapabilitySupport.NATIVE, e.support(Capability.OR_PREDICATE));
        assertEquals(CapabilitySupport.UNSUPPORTED, e.support(Capability.TIME_FILL));
        assertEquals(CapabilitySupport.UNSUPPORTED, e.support(Capability.NULLS_ORDERING));
    }

    @Test
    void emulatedNeverFailsButAlwaysWarns() throws Exception {
        // 关键性质：能模拟的照跑，但绝不静默 —— 调用方有权知道底下换了实现。
        JsonNode q = M.readTree("""
            { "model": "hotel_trade_mc",
              "select": [ { "kind": "measure", "measure": "gmv", "as": "g" } ],
              "orderBy": [ { "ref": "g", "direction": "desc", "nulls": "last" } ],
              "context": { "tenant": "t", "actor": "a", "purpose": "p" } }
            """);
        ValidationResult r = validator().validate(q);
        assertTrue(r.valid());
        assertEquals(1, r.warnings().size());
        assertEquals(WarningCode.CAPABILITY_EMULATED, r.warnings().get(0).code());
        assertTrue(r.warnings().get(0).message().contains("maxcompute"));
    }

    @Test
    void everyCapabilityHasAQueryFeatureThatTriggersIt() throws Exception {
        // 能力清单不该膨胀：每一项都必须真的被某个查询特性触发。
        // 这里用 capability-cases.json 的 capabilityMap 作为文档与实现的对账。
        JsonNode root = M.readTree(Files.newInputStream(conformanceDir().resolve("capability-cases.json")));
        Set<String> documented = new TreeSet<>();
        root.get("capabilityMap").fieldNames().forEachRemaining(documented::add);

        Set<String> declared = new TreeSet<>();
        for (Capability c : Capability.values()) declared.add(c.wire());

        assertEquals(declared, documented, "capabilityMap 与 Capability 枚举必须一一对应");
    }
}
