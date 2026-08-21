package dev.sqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.ModelSpec;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GetModel 的响应边界。
 *
 * <p>{@code docs/dialect.md} 的 ④ 写死了：物理绑定不出现在 GetModel 的响应里 ——
 * 客户端不该知道底下是哪张表、哪个分区列。<b>计算字段的表达式同属这一类</b>：
 * 它就是「这个字段是怎么算出来的」，里面写着物理列名、JSON 路径，
 * 严重时还写着一整段引擎原生 SQL。
 *
 * <p>这条边界靠的是 {@link ModelJson} 逐字段白名单式地拼输出，而不是把 record
 * 直接序列化。白名单容易在加新字段时被忘掉，所以这里盯着它。
 */
class ModelJsonTest {

    private static Path conformanceDir() {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static ModelSpec hotelTrade() throws Exception {
        return ModelSpecReader.fromPath(conformanceDir().resolve("model.hotel_trade.json"));
    }

    @Test
    void computedFieldsLookExactlyLikeOrdinaryFields() throws Exception {
        ModelSpec m = hotelTrade();
        // 夹具自己先立得住：这个模型确实带计算字段，否则下面的断言是空转的
        assertTrue(m.fields().stream().anyMatch(FieldSpec::isComputed),
                "model.hotel_trade.json 应当带计算字段，否则这组测试证明不了任何事");

        JsonNode out = ModelJson.of(m, true, false);
        JsonNode traffic = fieldNamed(out, "traffic_source");

        // 调用方看到的就是一个普通字段：安全边界与 UI 契约一件不少
        assertEquals("dimension", traffic.get("kind").asText());
        assertEquals("string", traffic.get("type").asText());
        assertEquals("流量来源", traffic.get("displayName").asText());
        assertTrue(traffic.get("selectable").asBoolean());
        assertEquals("[\"eq\",\"in\"]", traffic.get("allowedOps").toString());

        // 而「它是算出来的」这件事一个字都没漏
        assertFalse(traffic.has("expr"), "expr 泄漏进 GetModel: " + traffic);
        assertFalse(traffic.has("computed"),
                "连「是不是计算字段」都不该说 —— 说了就是在暴露物理结构");
    }

    @Test
    void noEngineNativeSqlAnywhereInTheResponse() throws Exception {
        // 最坏的一种泄漏：逐方言绑定里是一整段原生 SQL，带着物理列名。
        // 逐字段断言容易漏，所以这里直接对整份响应做子串检查。
        String json = ModelJson.of(hotelTrade(), true, false).toString();
        for (String leak : new String[]{
                "jsonb_array_length", "JSON_LENGTH", "JSON_EXTRACT",
                "$.source", "$.vip.level", "bindings", "jsonExtract"}) {
            assertFalse(json.contains(leak), "GetModel 的响应里出现了 \"" + leak + "\": " + json);
        }
    }

    @Test
    void theRawJsonColumnIsStillListedButUnusable() throws Exception {
        // profile 仍然出现在字段列表里 —— 这是有意的：前端据此知道「有这个字段但用不了」，
        // 而不是发现服务端在藏东西。能力全为假、allowedOps 为空，默认拒绝在这里说话。
        JsonNode profile = fieldNamed(ModelJson.of(hotelTrade(), true, false), "profile");
        assertFalse(profile.get("selectable").asBoolean());
        assertFalse(profile.get("filterable").asBoolean());
        assertEquals(0, profile.get("allowedOps").size());
    }

    private static JsonNode fieldNamed(JsonNode model, String name) {
        for (JsonNode f : model.get("fields")) {
            if (name.equals(f.get("name").asText())) return f;
        }
        throw new AssertionError("字段不存在: " + name);
    }
}
