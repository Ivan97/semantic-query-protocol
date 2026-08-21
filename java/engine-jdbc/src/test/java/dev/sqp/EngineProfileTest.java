package dev.sqp;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.*;
import dev.sqp.sql.*;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引擎画像文件与 Dialect 实现的一致性。
 *
 * <p>{@code engines/*.json} 是从 {@link Dialect#engineSpec()} 导出的。
 * 这组测试盯着它别漂移 —— 一旦方言改了能力却忘了重新导出，测试就红。
 */
class EngineProfileTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Path root() {
        for (String c : new String[]{"..", ".", "../.."}) {
            if (Files.isDirectory(Path.of(c, "engines"))) return Path.of(c);
        }
        throw new IllegalStateException("engines/ not found");
    }

    @Test
    void exportedProfilesMatchTheirDialects() throws Exception {
        Map<String, EngineSpec> loaded = ModelSpecReader.loadEngines(root().resolve("engines"));

        for (Dialect d : List.of(new MySqlDialect(), new MaxComputeDialect(), new PostgresDialect())) {
            EngineSpec fromFile = loaded.get(d.family());
            assertNotNull(fromFile, "缺少画像文件: " + d.family());
            EngineSpec fromCode = d.engineSpec();

            // 能力逐项比对 —— 画像文件与实现不得漂移
            for (Capability c : Capability.values()) {
                assertEquals(fromCode.support(c), fromFile.support(c),
                        d.family() + " 的 " + c.wire() + " 与代码不一致");
            }
            assertEquals(fromCode.hints().size(), fromFile.hints().size(), d.family());
            for (HintSpec h : fromCode.hints()) {
                HintSpec f = fromFile.hint(h.name());
                assertNotNull(f, d.family() + " 缺少 hint " + h.name());
                assertEquals(h.type(), f.type());
                assertEquals(h.min(), f.min());
                assertEquals(h.max(), f.max());
                assertEquals(h.values(), f.values());
            }
        }
    }

    @Test
    void modelCanReferenceASharedProfileByName() throws Exception {
        Map<String, EngineSpec> engines = ModelSpecReader.loadEngines(root().resolve("engines"));
        ModelSpec m = ModelSpecReader.fromNode(
                M.readTree("{\"name\":\"m\",\"fields\":[],\"engine\":\"maxcompute\"}"), engines);

        assertTrue(m.hasEngine());
        assertEquals("maxcompute", m.engine().family());
        // 画像属于引擎 —— 同一份被所有跑在该引擎上的模型共享
        assertEquals(CapabilitySupport.UNSUPPORTED,
                m.engine().support(Capability.CASE_INSENSITIVE_MATCH));
        assertNotNull(m.engine().hint("splitSize"));
    }

    @Test
    void referencingAMissingProfileFailsAtLoadTime() throws Exception {
        // 静默置空会让能力检查悄悄关掉 —— 那正是这套设计要消灭的失败模式。
        Map<String, EngineSpec> engines = ModelSpecReader.loadEngines(root().resolve("engines"));
        var node = M.readTree("{\"name\":\"m\",\"fields\":[],\"engine\":\"nope\"}");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ModelSpecReader.fromNode(node, engines));
        assertTrue(ex.getMessage().contains("nope"), ex.getMessage());
        assertTrue(ex.getMessage().contains("maxcompute"), "报错应列出可用画像");
    }
}
