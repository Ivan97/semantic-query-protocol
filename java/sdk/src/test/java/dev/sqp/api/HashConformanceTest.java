package dev.sqp.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.json.QueryWriter;
import dev.sqp.meta.ModelRegistry;
import dev.sqp.model.Query;
import dev.sqp.model.QueryOptions;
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
 * 规范形式与查询指纹的<b>跨语言</b>契约。
 *
 * <p>{@code queryHash} 是拿来做结果缓存与幂等键的，所以它必须跨实现相同。
 * 此前不是：Java 侧算的是 {@code record.toString()} 拼接、Python 侧
 * （{@code server.py}）算的是 protobuf 字节 —— 字段名都叫 {@code queryHash}，
 * 值永远对不上。而且给 record 改个字段名，全世界的指纹就都变了，
 * 幂等键跟着变意味着一次重构会让重试重新执行。
 *
 * <p>{@code conformance/hash-cases.json} 把三样东西钉死：规范形式串、
 * 指纹覆盖的那个串、以及指纹本身。三者都能用 {@code sha256sum} 手工复核 ——
 * 指纹不是一个只有实现自己知道的魔数。
 */
class HashConformanceTest {

    private static final ObjectMapper M = new ObjectMapper();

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

    record Case(String name, JsonNode query, String canonical,
                String semanticCanonical, String queryHash) {
        @Override public String toString() { return name; }
    }

    static Stream<Case> cases() throws Exception {
        JsonNode root = M.readTree(
                Files.newInputStream(conformanceDir().resolve("hash-cases.json")));
        List<Case> out = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            out.add(new Case(c.get("name").asText(), c.get("query"),
                    c.get("canonical").asText(), c.get("semanticCanonical").asText(),
                    c.get("queryHash").asText()));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void canonicalFormIsByteForByteWhatTheContractSays(Case c) throws Exception {
        ValidationResult vr = validator().validate(c.query());
        assertTrue(vr.valid(), () -> c.name() + " 没通过校验: " + vr.violations());
        assertEquals(c.canonical(), QueryWriter.canonicalString(vr.query()),
                () -> "规范形式与契约不符: " + c.name());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void fingerprintCoversTheSemanticSegmentOnly(Case c) throws Exception {
        ValidationResult vr = validator().validate(c.query());
        assertTrue(vr.valid());
        Query q = vr.query();
        Query semantic = new Query(q.model(), q.select(), q.where(), q.orderBy(), q.page(),
                                   null, QueryOptions.UNSET);
        assertEquals(c.semanticCanonical(), QueryWriter.canonicalString(semantic),
                () -> "指纹覆盖的那个串与契约不符: " + c.name());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void queryHashMatchesTheContract(Case c) throws Exception {
        ValidationResult vr = validator().validate(c.query());
        assertTrue(vr.valid());
        assertEquals(c.queryHash(), ValidatingQueryService.queryHash(vr.query()),
                () -> "指纹与契约不符: " + c.name());
    }

    @Test
    void keyOrderAndNonSemanticSegmentsDoNotMoveTheFingerprint() throws Exception {
        // 这三条用例的查询语义完全一样，只是键序不同、带不带 options 不同。
        // 指纹必须完全相同 —— 否则结果缓存会按「调用方怎么敲键盘」分片
        List<Case> all = cases().toList();
        String minimal = find(all, "hash/minimal").queryHash();
        assertEquals(minimal, find(all, "hash/key-order-is-normalized").queryHash(),
                "键序不该影响指纹");
        assertEquals(minimal,
                find(all, "hash/context-and-options-do-not-change-the-fingerprint").queryHash(),
                "options 不改变结果，不该影响指纹");

        // 但 canonical 是【完整】的规范形式，options 在里面必须看得见 ——
        // 指纹和规范形式覆盖的范围不同，这一点别混
        assertNotEquals(find(all, "hash/minimal").canonical(),
                find(all, "hash/context-and-options-do-not-change-the-fingerprint").canonical(),
                "完整规范形式里 options 必须出现");
    }

    private static Case find(List<Case> all, String name) {
        return all.stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }
}
