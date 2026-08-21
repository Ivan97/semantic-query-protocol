package dev.sqp;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.*;
import dev.sqp.model.Fn;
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
            // 函数支持度同样逐项比对。这一项比能力更容易漂：新加一个中性函数时，
            // 方言的 switch 会编译失败提醒你写实现，但【画像文件不会】——
            // 于是很容易出现「实现写了、画像没声明」，表现为模型莫名装不上去
            for (Fn f : Fn.values()) {
                assertEquals(fromCode.support(f), fromFile.support(f),
                        d.family() + " 的函数 " + f.wire() + " 与代码不一致");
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
    void splitPartIsTheOneFunctionTheEnginesDisagreeOn() {
        // 「函数三态」需要有东西可证伪。全部 native 的清单证明不了默认拒绝真的在工作 ——
        // 就像 Postgres 接进来之前，两个方言的 nullsOrdering 都是 emulated，
        // 「模拟得语义等价」那句话没有任何东西可以反驳它。
        //
        // splitPart 是真实的分歧：Postgres / MaxCompute 原生有，MySQL 只能用
        // SUBSTRING_INDEX 凑，而越界时两者结果不同 —— 不等价的近似实现
        // 应当声明 unsupported，不是 emulated。
        assertEquals(CapabilitySupport.UNSUPPORTED,
                new MySqlDialect().engineSpec().support(Fn.SPLIT_PART));
        assertEquals(CapabilitySupport.NATIVE,
                new PostgresDialect().engineSpec().support(Fn.SPLIT_PART));
        assertEquals(CapabilitySupport.NATIVE,
                new MaxComputeDialect().engineSpec().support(Fn.SPLIT_PART));

        // 且没有任何一个方言用 emulated 蒙混过关
        for (Dialect d : List.of(new MySqlDialect(), new MaxComputeDialect(),
                                 new PostgresDialect())) {
            for (Fn f : Fn.values()) {
                assertNotEquals(CapabilitySupport.EMULATED, d.engineSpec().support(f),
                        d.family() + " 把 " + f.wire() + " 声明成 emulated —— "
                        + "对函数，等价要有人举证，见 EngineSpec.support(Fn) 的说明");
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
