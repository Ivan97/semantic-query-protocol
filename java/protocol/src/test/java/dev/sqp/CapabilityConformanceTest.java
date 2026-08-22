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
                .with(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade.json")))
                .with(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade_mc.json")))
                .with(ModelSpecReader.fromPath(cd.resolve("model.hotel_trade_none.json")));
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

    /**
     * 每一项能力都必须有一条「在什么都不支持的引擎上被拒」的用例。
     *
     * <p>「unsupported 必须被拒」这条不变量，<b>只对真的有画像声明它 unsupported
     * 的能力生效</b>。而 {@code orPredicate} / {@code notPredicate} /
     * {@code filteredMeasure} / {@code cursorPagination} / {@code nullsOrdering}
     * 在三个真方言上处处 native —— 校验器要是压根没接它们，
     * <b>没有任何一条用例会红</b>，因为那条分支永远走不到。
     *
     * <p>{@code hotel_trade_none} 把九项<b>全部</b>声明为 unsupported，
     * 于是每一条分支都有人走。这条用例守的是「别再漏」：
     * 加第十项能力时，忘了写它的拒绝用例，这里就红。
     */
    @Test
    void everyCapabilityHasARejectionCaseOnTheEngineThatSupportsNothing() throws Exception {
        JsonNode root = M.readTree(Files.newInputStream(
                conformanceDir().resolve("capability-cases.json")));

        Map<String, JsonNode> byName = new LinkedHashMap<>();
        for (JsonNode c : root.get("cases")) byName.put(c.get("name").asText(), c);

        List<String> missing = new ArrayList<>();
        for (Capability c : Capability.values()) {
            String want = "cap/none/" + c.wire();
            JsonNode found = byName.get(want);
            if (found == null) { missing.add(want); continue; }
            assertEquals("hotel_trade_none", found.get("query").get("model").asText(),
                    want + " 必须打在什么都不支持的画像上，否则证明不了那条分支走得到");
            assertTrue(keys(found.get("expect").get("violations")).stream()
                            .anyMatch(k -> k.startsWith(ErrorCode.CAPABILITY_NOT_SUPPORTED)),
                    want + " 必须期望 CAPABILITY_NOT_SUPPORTED");
        }
        assertEquals(List.of(), missing,
                "这些能力没有「被拒」的用例 —— 校验器漏接它们不会有人发现: " + missing);
    }
}
