package dev.sqp.console;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.sqp.api.ValidatingQueryService;
import dev.sqp.jdbc.JdbcExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import dev.sqp.json.ModelSpecReader;
import dev.sqp.meta.ModelLinter;
import dev.sqp.meta.ModelSpec;
import dev.sqp.validate.ValidationWarning;
import dev.sqp.validate.Violation;
import dev.sqp.model.CompareOp;
import dev.sqp.model.Literal;
import dev.sqp.model.Predicate;
import dev.sqp.sql.Dialect;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 控制台开发服务端。
 *
 * <p><b>不是生产组件</b>：没有鉴权、没有限流、没有 TLS，只绑回环地址。
 * 它存在的目的是把协议层的校验、方言层的 SQL 生成、以及 JDBC 的真实执行
 * 摆到浏览器里看得见的地方。
 *
 * <p>刻意只用 JDK 自带的 {@code com.sun.net.httpserver} —— 引一个 Web 框架进来，
 * 就得连带解释框架的一堆约定，而这个仓库要展示的是协议，不是框架。
 *
 * <p>启动：{@code mvn -f java/pom.xml -pl console -am exec:java}
 */
public final class ConsoleServer {

    private final Catalog catalog;
    private final Map<String, ValidatingQueryService> services = new LinkedHashMap<>();
    private final Map<String, JdbcExecutor> executors = new LinkedHashMap<>();
    private final QueryHandlers queries;
    private final FieldValues fieldValues;

    /**
     * 控制面的模型定义存储。
     *
     * <p><b>和 {@code Catalog} 用的是同一个 {@link dev.sqp.control.ModelStore}</b> ——
     * 这是整件事的关键。两边各用各的存储，控制面就还是「能写不能用」：
     * 写进去的模型数据面查不到，而且没有任何东西说得出为什么。
     *
     * <p>写成功之后调 {@code catalog.reload()}。什么时候重载是<b>部署策略</b>，
     * 所以它是个钩子，不写死在存储层里。
     *
     * <p>控制面<b>本来就该是另一个部署单元</b>（安全姿态、变更频率、
     * 可用性耦合全都不同），挂在同一个进程上只是图省事。
     * 见 {@code docs/design/semantic-layer.md}。
     */
    private final ModelDefinitions definitions;

    ConsoleServer(Catalog catalog, dev.sqp.control.ModelStore store) {
        this.catalog = catalog;
        this.definitions = new ModelDefinitions(store, catalog::reload);
        for (String family : Catalog.dialectNames()) {
            Dialect d = Catalog.dialect(family);
            JdbcExecutor exec = JdbcExecutor.forUrl(
                    catalog.jdbcUrl(), catalog.jdbcUser(), catalog.jdbcPassword(), d);
            executors.put(family, exec);
            // 传【来源】不是当下那份快照：传快照的话这个 service 就永远停在
            // 启动那一刻 —— 控制面改完模型它照旧用旧的，而且说不出自己在用旧的。
            services.put(family, new ValidatingQueryService(
                    catalog.source(family), exec, ConsoleServer::demoRowFilter));
        }
        this.queries = new QueryHandlers(catalog, services, executors);
        this.fieldValues = new FieldValues(catalog, services);
    }

    /**
     * 演示用的行级安全策略：{@code actor} 形如 {@code seller:亚朵酒店} 时，
     * 该主体只能看到自己的行。
     *
     * <p>放在这里是为了让控制台的 SQL 预览里<b>看得见那个凭空多出来的条件</b> ——
     * 「漏配的是模型，不是调用点」这句话，看到注入后的 SQL 才有说服力。
     *
     * <p>真实系统里这应当来自权限服务，而不是一个 startsWith。
     */
    static Predicate demoRowFilter(ModelSpec model, String actor) {
        if (actor == null || !actor.startsWith("seller:")) return null;
        if (model.field("seller_nick").isEmpty()) return null;
        String nick = actor.substring("seller:".length());
        if (nick.isBlank()) return null;
        return new Predicate.Comparison("seller_nick", CompareOp.EQ, new Literal.Str(nick));
    }

    // ------------------------------------------------------------------ 路由

    private void handle(HttpExchange ex) throws IOException {
        Json.cors(ex);
        if ("OPTIONS".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }

        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        try {
            if (path.equals("/api/health") && method.equals("GET")) { health(ex); return; }
            if (path.equals("/api/engines") && method.equals("GET")) { engines(ex); return; }
            if (path.equals("/api/models") && method.equals("GET")) { models(ex); return; }

            // 控制面。路径与数据面的 /api/models 【刻意分开】：
            // 那边返回的是投影（物理绑定、行过滤都摘掉了），这边是作者写的原文。
            // 同一个 URL 上放两个资源，迟早有人把 GET 到的东西 PUT 回来 ——
            // 那会安静地丢掉整段 physical。
            if (definitions.route(ex, path, method)) return;

            if (path.startsWith("/api/models/") && method.equals("GET")) {
                String rest = path.substring("/api/models/".length());
                String[] parts = rest.split("/");
                if (parts.length == 1) { modelDetail(ex, dec(parts[0])); return; }
                // /api/models/{name}/fields/{field}/values
                if (parts.length == 4 && parts[1].equals("fields") && parts[3].equals("values")) {
                    fieldValues.handle(ex, dec(parts[0]), dec(parts[2]));
                    return;
                }
            }

            if (method.equals("POST")) {
                switch (path) {
                    case "/api/validate" -> { queries.validate(ex); return; }
                    case "/api/ast" -> { queries.ast(ex); return; }
                    case "/api/explain" -> { queries.explain(ex); return; }
                    case "/api/query" -> { queries.query(ex); return; }
                    case "/api/compact" -> { queries.compact(ex); return; }
                    // 控制面。只读：lint 一份模型定义，不写入任何东西。
                    // 生产里它该是另一个部署单元，见 docs/design/semantic-layer.md
                    case "/api/lint-model" -> { lintModel(ex); return; }
                    default -> { }
                }
            }

            Json.sendError(ex, 404, "NOT_FOUND", "没有这个端点: " + method + " " + path);
        } catch (IllegalArgumentException e) {
            Json.sendError(ex, 400, "BAD_REQUEST", String.valueOf(e.getMessage()));
        } catch (Exception e) {
            // 开发服务端，把真实原因说出来比藏起来有用
            Json.sendError(ex, 500, "INTERNAL", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            ex.close();
        }
    }

    private static String dec(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------- 元数据端点

    /**
     * 只回连通性。
     *
     * <p>方言清单刻意<b>不</b>放在这里 —— 它由 {@code /api/engines} 唯一提供。
     * 同一份清单出现在两个端点，迟早会漂移成两份。
     */
    private void health(HttpExchange ex) throws IOException {
        ObjectNode out = Json.obj();
        out.put("status", "ok");
        out.put("mysql", catalog.databaseAvailable());
        Json.send(ex, 200, out);
    }

    private void engines(HttpExchange ex) throws IOException {
        ObjectNode out = Json.obj();
        ArrayNode arr = out.putArray("engines");
        for (String family : Catalog.dialectNames()) {
            arr.add(ModelJson.engine(Catalog.dialect(family).engineSpec()));
        }
        Json.send(ex, 200, out);
    }

    /**
     * lint 一份模型定义。<b>只读</b> —— 不写入任何东西。
     *
     * <p>补的是一个现存的不对称：{@code /api/validate} 让调用方在提交查询前自检，
     * 而<b>模型作者没有对应的东西</b> —— lint 今天只在服务端启动时跑，
     * 模型写错要等部署才知道。
     *
     * <p>请求体就是<b>模型定义文档本身</b>，不是一个包着它的信封：
     * 模型作者手上有的就是那个 JSON 文件，让他再包一层没有意义。
     *
     * <p><b>永不抛</b>：文档读不成 {@code ModelSpec} 时返回一条
     * {@code MODEL_UNPARSEABLE}，而不是 500。
     */
    private void lintModel(HttpExchange ex) throws IOException {
        JsonNode doc;
        try {
            doc = Json.readBody(ex);
        } catch (RuntimeException e) {
            ObjectNode out = Json.obj();
            out.put("valid", false);
            ObjectNode v = out.putArray("violations").addObject();
            v.put("code", dev.sqp.validate.ErrorCode.MODEL_UNPARSEABLE);
            v.put("category", "INVALID_REQUEST");
            v.put("message", e.getMessage() == null ? e.toString() : e.getMessage());
            v.put("target", "/");
            v.put("retryable", false);
            out.set("warnings", Json.arr());
            Json.send(ex, 200, out);
            return;
        }

        ModelLinter.Result r = ModelSpecReader.lintDocument(doc);
        ObjectNode out = Json.obj();
        out.put("valid", r.ok());
        ArrayNode vs = out.putArray("violations");
        for (Violation v : r.violations()) {
            ObjectNode n = vs.addObject();
            n.put("code", v.code());
            n.put("category", v.category().wire());
            Json.putOrNull(n, "message", v.message());
            // 模型内路径（/fields/3/name、grain[0]），不是查询的 JSON Pointer
            Json.putOrNull(n, "target", v.target());
            n.put("retryable", v.retryable());
        }
        ArrayNode ws = out.putArray("warnings");
        for (ValidationWarning w : r.warnings()) {
            ObjectNode n = ws.addObject();
            n.put("code", w.code());
            Json.putOrNull(n, "message", w.message());
            Json.putOrNull(n, "target", w.target());
        }
        Json.send(ex, 200, out);
    }

    private void models(HttpExchange ex) throws IOException {
        ObjectNode out = Json.obj();
        ArrayNode arr = out.putArray("models");
        for (ModelSpec m : catalog.models("mysql")) {
            String family = catalog.defaultDialect(m.name());
            ModelSpec resolved = catalog.model(family, m.name()).orElse(m);
            ObjectNode n = arr.addObject();
            n.put("name", resolved.name());
            Json.putOrNull(n, "displayName", resolved.displayName());
            // 模型没声明引擎时，engineFamily 是【控制台按方言注入的】而不是模型的。
            // 用 engineDeclared 把这件事说出来，否则界面会把注入的画像当成声明
            n.put("engineFamily", family);
            n.put("engineDeclared", catalog.engineDeclared(resolved.name()));
            n.put("fieldCount", resolved.fields().size());
            n.put("executable", catalog.isExecutable(resolved.name()));
            // 逐方言绑定的代价要看得见：这个模型在哪些引擎上装不上去，以及为什么
            ObjectNode unloadable = n.putObject("unloadableOn");
            catalog.unloadableOn(resolved.name()).forEach(unloadable::put);
        }
        Json.send(ex, 200, out);
    }

    private void modelDetail(HttpExchange ex, String name) throws IOException {
        String family = Params.dialect(ex, catalog.defaultDialect(name));
        ModelSpec m = catalog.model(family, name).orElse(null);
        if (m == null) {
            Json.sendError(ex, 404, "MODEL_NOT_FOUND", "没有这个模型: " + name);
            return;
        }
        Json.send(ex, 200, ModelJson.of(m, catalog.isExecutable(name),
                catalog.engineDeclared(name)));
    }

    // ------------------------------------------------------------------ 启动

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(env("SQP_CONSOLE_PORT", "8090"));
        String url = env("SQP_MYSQL_URL", "jdbc:mysql://127.0.0.1:13306/sqp"
                + "?characterEncoding=UTF-8&connectionCollation=utf8mb4_0900_ai_ci");
        String user = env("SQP_MYSQL_USER", "root");
        String password = env("SQP_MYSQL_PASSWORD", "sqp");

        Path conformance = conformanceDir();

        // 模型定义存哪儿：能连上库就用 MySQL，连不上退回内存。
        //
        // 退回是刻意的 —— 控制台在没有数据库时仍然要能做校验与 SQL 预览，
        // 而模型定义是它的输入。但退回这件事【必须说出来】，见启动横幅：
        // 悄悄退回内存的话，用户会以为自己改的模型存下来了。
        dev.sqp.control.ModelStore store;
        String storeKind;
        try (var probe = java.sql.DriverManager.getConnection(url, user, password)) {
            probe.isValid(3);
            store = new dev.sqp.store.MySqlModelStore(
                    () -> java.sql.DriverManager.getConnection(url, user, password),
                    java.time.Clock.systemUTC());
            storeKind = "MySQL " + url;
        } catch (Exception e) {
            store = new dev.sqp.control.InMemoryModelStore();
            storeKind = "内存 ——【进程一停就没了】，因为连不上库: " + e.getMessage();
        }

        Catalog catalog = new Catalog(store, conformance, url, user, password);
        ConsoleServer server = new ConsoleServer(catalog, store);

        // 只绑回环。开发工具不该顺手在局域网里暴露一个能执行 SQL 的端点。
        HttpServer http = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        http.createContext("/api", server::handle);
        http.setExecutor(Executors.newFixedThreadPool(8));
        http.start();

        System.out.println("控制台服务端: http://127.0.0.1:" + port + "/api");
        System.out.println("  模型来源: " + storeKind);
        System.out.println("  播种目录: " + conformance.toAbsolutePath()
                + "（只在存储里没有该模型时写入）");
        System.out.println("  数据库: " + (catalog.databaseAvailable()
                ? "已连接 " + url
                : "不可用 —— 校验与 SQL 预览仍可用，执行已禁用。"
                  + "先跑 docker compose -f docker/compose.yaml up -d"));
    }

    private static String env(String k, String fallback) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static Path conformanceDir() {
        for (String c : new String[]{"conformance", "../conformance", "../../conformance"}) {
            Path p = Path.of(c);
            if (Files.isDirectory(p)) return p;
        }
        throw new IllegalStateException("找不到 conformance/ 目录");
    }
}
