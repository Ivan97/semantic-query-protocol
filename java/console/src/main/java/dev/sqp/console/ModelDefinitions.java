package dev.sqp.console;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import dev.sqp.control.ModelStore;
import dev.sqp.control.ModelSummary;
import dev.sqp.control.ModelWriteService;
import dev.sqp.control.StoredModel;
import dev.sqp.validate.ValidationWarning;
import dev.sqp.validate.Violation;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * 控制面的 HTTP 面 —— 模型定义的读写。
 *
 * <h2>为什么不是 {@code /api/models}</h2>
 *
 * <p>那条路径已经被<b>数据面</b>占了，返回的是 {@code ModelSpec} —— 一个<b>投影</b>，
 * 物理绑定、行过滤都摘掉了。控制面要的是<b>作者写的那份原文</b>，因为你接下来
 * 要改它再写回去。
 *
 * <p>同一个 URL 上放两个不同的资源，迟早有人拿 {@code GET} 到的东西去
 * {@code PUT} 回来 —— 而那会把物理绑定整段丢掉，安静地。
 * 所以路径分开：{@code /api/model-definitions}，与 RPC 名字对齐。
 *
 * <h2>版本号走 {@code If-Match}</h2>
 *
 * <p>{@code PUT} 与 {@code DELETE} 的版本号从 {@code If-Match} 请求头取 ——
 * HTTP 里这件事本来就有标准写法，自己在 body 里再发明一个字段没有理由。
 * 缺了这个头就是 {@code MODEL_VERSION_REQUIRED}：<b>没有「无条件写入」这个选项</b>。
 *
 * <p>状态码一律由 {@code ErrorCategory} 给（冲突是 409），不在这里另立一套 ——
 * 两处各说各的，迟早会漂移成两份。
 */
final class ModelDefinitions {

    private final ModelWriteService service;
    private final Runnable afterWrite;

    ModelDefinitions(ModelStore store) {
        this(store, () -> { });
    }

    /**
     * @param afterWrite 每次写入成功之后跑一下。参考实现拿它去重载数据面的模型 ——
     *                   不重载的话，控制面写进去的东西<b>数据面看不见</b>，
     *                   而这正是这一整轮要修的那件事。
     *                   <p>什么时候重载是<b>部署策略</b>（轮询、TTL、写完就刷、
     *                   订阅变更），所以它是个钩子而不是写死在存储层里。
     */
    ModelDefinitions(ModelStore store, Runnable afterWrite) {
        store.initialize();
        this.service = new ModelWriteService(store);
        this.afterWrite = afterWrite;
    }

    /**
     * 路由。<b>只写一处</b> —— 测试挂的是这个方法，不是它的复制品。
     *
     * <p>路由在两处各写一份的话，测试验的是测试自己那一份，
     * 而真正在跑的那份没人管。与 {@code Fanout.plan} 只写一处同一条理由。
     *
     * @return 处理了返回 true；没匹配上返回 false，交回调用方继续找
     */
    boolean route(HttpExchange ex, String path, String method) throws IOException {
        if (path.equals("/api/model-definitions")) {
            switch (method) {
                case "GET"  -> { list(ex);   return true; }
                case "POST" -> { create(ex); return true; }
                default -> { return false; }
            }
        }
        if (path.startsWith("/api/model-definitions/")) {
            String name = URLDecoder.decode(
                    path.substring("/api/model-definitions/".length()), StandardCharsets.UTF_8);
            switch (method) {
                case "GET"    -> { get(ex, name);    return true; }
                case "PUT"    -> { update(ex, name); return true; }
                case "DELETE" -> { delete(ex, name); return true; }
                default -> { return false; }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ 读

    void list(HttpExchange ex) throws IOException {
        ObjectNode out = Json.obj();
        ArrayNode arr = out.putArray("models");
        for (ModelSummary m : service.list()) {
            ObjectNode n = arr.addObject();
            n.put("name", m.name());
            n.put("version", m.version());
            n.put("updatedAt", m.updatedAt().toString());
        }
        Json.send(ex, 200, out);
    }

    void get(HttpExchange ex, String name) throws IOException {
        Optional<StoredModel> m = service.get(name);
        if (m.isEmpty()) {
            Json.sendError(ex, 400, dev.sqp.validate.ErrorCode.MODEL_NOT_FOUND,
                    "没有这个模型定义: " + name);
            return;
        }
        Json.send(ex, 200, definition(m.get()));
    }

    // ------------------------------------------------------------------ 写

    void create(HttpExchange ex) throws IOException {
        respond(ex, service.create(body(ex)));
    }

    void update(HttpExchange ex, String name) throws IOException {
        respond(ex, service.update(name, body(ex), ifMatch(ex)));
    }

    /** 写成功了才重载 —— 被拒的写入什么都没改，重载纯属浪费。 */
    private void reloadIfChanged(boolean changed) {
        if (changed) afterWrite.run();
    }

    void delete(HttpExchange ex, String name) throws IOException {
        List<Violation> vs = service.delete(name, ifMatch(ex));
        reloadIfChanged(vs.isEmpty());
        if (vs.isEmpty()) {
            Json.send(ex, 200, Json.obj().set("violations", Json.arr()));
            return;
        }
        ObjectNode out = Json.obj();
        violations(out, vs);
        Json.send(ex, status(vs), out);
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 请求体<b>就是模型定义文档本身</b>，不是一个包着它的信封。
     *
     * <p>与 {@code /api/lint-model} 同一条：模型作者手上有的就是那个 JSON 文件，
     * 让他再包一层没有意义。
     *
     * <p>这里刻意<b>不</b>先解析成 {@code JsonNode} 再序列化回去 ——
     * 那一趟会重排键、归一化数字，作者写的那份就回不来了。原始字节直接往下传。
     */
    private static String body(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** 缺了这个头，{@code ModelWriteService} 会报 {@code MODEL_VERSION_REQUIRED}。 */
    private static String ifMatch(HttpExchange ex) {
        String v = ex.getRequestHeaders().getFirst("If-Match");
        return v == null ? null : v.replace("\"", "").trim();
    }

    private void respond(HttpExchange ex, ModelWriteService.Result r) throws IOException {
        reloadIfChanged(r.ok());
        ObjectNode out = Json.obj();
        if (r.ok()) {
            out.setAll(definition(r.stored()));
            out.set("violations", Json.arr());
        } else {
            violations(out, r.violations());
        }
        ArrayNode ws = out.putArray("warnings");
        for (ValidationWarning w : r.warnings()) {
            ObjectNode n = ws.addObject();
            n.put("code", w.code());
            Json.putOrNull(n, "message", w.message());
            Json.putOrNull(n, "target", w.target());
        }
        Json.send(ex, r.ok() ? 200 : status(r.violations()), out);
    }

    private static ObjectNode definition(StoredModel m) {
        ObjectNode n = Json.obj();
        n.put("name", m.name());
        // 逐字节原样。存进引擎的 JSON 列型会重排键、把 1.50 归一成 1.5，
        // 而 lint 的 violation 正是用 JSON Pointer 指进这份文档的。
        n.put("modelJson", m.document());
        n.put("version", m.version());
        n.put("updatedAt", m.updatedAt().toString());
        return n;
    }

    private static void violations(ObjectNode out, List<Violation> vs) {
        ArrayNode arr = out.putArray("violations");
        for (Violation v : vs) {
            ObjectNode n = arr.addObject();
            n.put("code", v.code());
            n.put("category", v.category().wire());
            Json.putOrNull(n, "message", v.message());
            Json.putOrNull(n, "target", v.target());
            n.put("retryable", v.retryable());
        }
    }

    /** 状态码由类别给，不在这里另立一套 —— 冲突是 409，其余是 400。 */
    private static int status(List<Violation> vs) {
        return vs.isEmpty() ? 200 : vs.get(0).category().httpStatus();
    }
}
