package dev.sqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.sqp.control.InMemoryModelStore;
import dev.sqp.validate.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 控制面写入的 HTTP 面，真起一个服务器打一遍。
 *
 * <p>挂的是 {@link ModelDefinitions#route} <b>本身</b>，不是它的复制品 ——
 * 路由在测试里重写一份的话，验的是测试自己那一份，真在跑的那份没人管。
 *
 * <p>这一组守着三件只有到了 HTTP 这一层才看得见的事：
 *
 * <ol>
 *   <li><b>请求体逐字节往下传</b>。中途过一遍 {@code JsonNode} 再序列化回去，
 *       键会被重排、{@code 1.50} 会变成 {@code 1.5} —— 而 lint 的 violation
 *       正是用 JSON Pointer 指进作者写的那份文档的</li>
 *   <li><b>版本冲突是 409 不是 400</b>。400 的含义是「你的请求本身有毛病」，
 *       会让调用方去检查参数 —— 完全错误的方向</li>
 *   <li><b>缺 {@code If-Match} 就是拒绝</b>，不是「那就无条件写吧」</li>
 * </ol>
 */
class ModelDefinitionsHttpTest {

    private static final ObjectMapper M = new ObjectMapper();

    private HttpServer server;
    private String base;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        ModelDefinitions defs = new ModelDefinitions(new InMemoryModelStore());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", ex -> {
            try {
                if (!defs.route(ex, ex.getRequestURI().getPath(), ex.getRequestMethod())) {
                    Json.sendError(ex, 404, "NOT_FOUND", "没有这个端点");
                }
            } finally {
                ex.close();
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() { server.stop(0); }

    // ------------------------------------------------------------------ 工具

    private record Res(int status, JsonNode body) {}

    private Res send(String method, String path, String body, String ifMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (ifMatch != null) b.header("If-Match", ifMatch);
        HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), M.readTree(r.body()));
    }

    private static String fixture(String name) throws Exception {
        for (String c : new String[]{"../conformance", "conformance", "../../conformance"}) {
            Path p = Path.of(c, "model." + name + ".json");
            if (Files.exists(p)) return Files.readString(p);
        }
        throw new IllegalStateException("conformance/ not found");
    }

    private static String firstCode(JsonNode body) {
        return body.get("violations").get(0).get("code").asText();
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void createThenReadBackGivesTheExactBytesThatWereSent() throws Exception {
        String doc = fixture("hotel_trade_rel");

        Res created = send("POST", "/api/model-definitions", doc, null);
        assertEquals(200, created.status());
        assertEquals("1", created.body().get("version").asText());

        Res got = send("GET", "/api/model-definitions/hotel_trade_rel", null, null);
        assertEquals(200, got.status());
        assertEquals(doc, got.body().get("modelJson").asText(),
                "请求体不该在路上被重新序列化过 —— 键序、1.50 这类东西都会变");
    }

    /**
     * 一份<b>格式很不老实但完全合法</b>的模型：缩进乱、键不按顺序、
     * 数字写成 {@code 1.0}。它必须原样回来。
     */
    @Test
    void oddFormattingSurvivesTheRoundTrip() throws Exception {
        String doc = "{\"name\":\"odd\",   \"fields\":[\n"
                + "  {\"type\":\"string\",\"name\":\"city\",\"kind\":\"dimension\"}\n"
                + "],\"limits\":{\"maxRows\":100}}";

        assertEquals(200, send("POST", "/api/model-definitions", doc, null).status());
        Res got = send("GET", "/api/model-definitions/odd", null, null);
        assertEquals(doc, got.body().get("modelJson").asText());
    }

    @Test
    void aModelThatFailsLintIsRejectedAndNothingIsStored() throws Exception {
        Res r = send("POST", "/api/model-definitions", """
                {"name":"bad","fields":[
                  {"name":"city","kind":"dimension","type":"string","filterable":false}],
                 "physical":{"table":"t","partitionKeys":[{"field":"city","required":true}]}}
                """, null);

        assertEquals(400, r.status());
        assertFalse(r.body().get("violations").isEmpty());

        Res list = send("GET", "/api/model-definitions", null, null);
        assertTrue(list.body().get("models").isEmpty(), "被拒的写入不该留下任何东西");
    }

    @Test
    void anIllegalNameIsRejectedBeforeItReachesAnyStorage() throws Exception {
        Res r = send("POST", "/api/model-definitions",
                "{\"name\":\"Trade\",\"fields\":["
                + "{\"name\":\"a\",\"kind\":\"dimension\",\"type\":\"string\"}]}", null);
        assertEquals(400, r.status());
        assertEquals(ErrorCode.MODEL_NAME_INVALID, firstCode(r.body()));
    }

    @Test
    void writingWithoutIfMatchIsRefusedRatherThanTreatedAsUnconditional() throws Exception {
        String doc = fixture("hotel_visit");
        send("POST", "/api/model-definitions", doc, null);

        Res put = send("PUT", "/api/model-definitions/hotel_visit", doc, null);
        assertEquals(400, put.status());
        assertEquals(ErrorCode.MODEL_VERSION_REQUIRED, firstCode(put.body()));

        Res del = send("DELETE", "/api/model-definitions/hotel_visit", null, null);
        assertEquals(400, del.status());
        assertEquals(ErrorCode.MODEL_VERSION_REQUIRED, firstCode(del.body()));

        assertEquals(200, send("GET", "/api/model-definitions/hotel_visit", null, null).status(),
                "两次被拒之后模型还得在");
    }

    /**
     * 版本冲突是 <b>409</b>，而且 {@code retryable} 为真。
     *
     * <p>落进 400 的话调用方会去检查自己的参数 —— 完全错误的方向。
     * 正确的下一步是重读、合并、再写。
     */
    @Test
    void aStaleIfMatchIsFourZeroNineNotFourHundred() throws Exception {
        String doc = fixture("hotel_visit");
        send("POST", "/api/model-definitions", doc, null);
        assertEquals(200, send("PUT", "/api/model-definitions/hotel_visit", doc, "1").status());

        Res stale = send("PUT", "/api/model-definitions/hotel_visit", doc, "1");
        assertEquals(409, stale.status());
        assertEquals(ErrorCode.MODEL_VERSION_CONFLICT, firstCode(stale.body()));
        assertEquals("CONFLICT", stale.body().get("violations").get(0).get("category").asText());
        assertTrue(stale.body().get("violations").get(0).get("retryable").asBoolean());
    }

    /** 引号形式的 ETag（{@code If-Match: "2"}）也得认 —— HTTP 里那是标准写法。 */
    @Test
    void quotedEtagFormIsAccepted() throws Exception {
        String doc = fixture("hotel_visit");
        send("POST", "/api/model-definitions", doc, null);

        Res r = send("PUT", "/api/model-definitions/hotel_visit", doc, "\"1\"");
        assertEquals(200, r.status());
        assertEquals("2", r.body().get("version").asText());
    }

    @Test
    void deleteWithTheRightVersionActuallyRemovesIt() throws Exception {
        String doc = fixture("hotel_visit");
        send("POST", "/api/model-definitions", doc, null);

        Res del = send("DELETE", "/api/model-definitions/hotel_visit", null, "1");
        assertEquals(200, del.status());
        assertTrue(del.body().get("violations").isEmpty());
        assertEquals(400, send("GET", "/api/model-definitions/hotel_visit", null, null).status());
    }

    @Test
    void listCarriesVersionsButNotDocuments() throws Exception {
        send("POST", "/api/model-definitions", fixture("hotel_visit"), null);
        send("POST", "/api/model-definitions", fixture("hotel_trade_rel"), null);

        Res list = send("GET", "/api/model-definitions", null, null);
        JsonNode models = list.body().get("models");
        assertEquals(2, models.size());
        assertEquals("hotel_trade_rel", models.get(0).get("name").asText(), "按名字排序");
        assertEquals("hotel_visit", models.get(1).get("name").asText());
        for (JsonNode m : models) {
            assertTrue(m.has("version"));
            assertFalse(m.has("modelJson"), "列表不该带文档");
        }
    }

    /**
     * 数据面的 {@code /api/models} 与控制面的 {@code /api/model-definitions}
     * <b>不是同一个资源</b>，所以路径也不该是同一个。
     *
     * <p>这条守的是那个混起来之后必然会发生的事：有人把 {@code GET} 到的投影
     * {@code PUT} 回去，安静地丢掉整段 {@code physical}。
     */
    @Test
    void theControlPlanePathIsNotTheDataPlanePath() throws Exception {
        assertEquals(404, send("GET", "/api/models", null, null).status());
    }
}
