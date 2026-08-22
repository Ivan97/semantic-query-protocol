package dev.sqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import dev.sqp.api.*;
import dev.sqp.json.QueryWriter;
import dev.sqp.compact.CompactParser;
import dev.sqp.compact.CompactResult;
import dev.sqp.jdbc.JdbcExecutor;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.Query;
import dev.sqp.sql.SqlStatement;
import dev.sqp.validate.QueryValidator;
import dev.sqp.validate.ValidationResult;
import dev.sqp.validate.ValidationWarning;
import dev.sqp.validate.Violation;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 校验 / AST / SQL 预览 / 执行 / 紧凑形式脱糖。
 *
 * <p>一条贯穿这几个端点的规则：<b>校验失败一律 200</b>。
 * 它是业务结果不是传输错误，而且一次可能有多条违规 ——
 * HTTP 状态码承载不了「这里有 5 个问题」。
 */
final class QueryHandlers {

    private final Catalog catalog;
    private final Map<String, ValidatingQueryService> services;
    private final Map<String, JdbcExecutor> executors;

    QueryHandlers(Catalog catalog, Map<String, ValidatingQueryService> services,
                  Map<String, JdbcExecutor> executors) {
        this.catalog = catalog;
        this.services = services;
        this.executors = executors;
    }

    // -------------------------------------------------------------- validate

    void validate(HttpExchange ex) throws IOException {
        Req r = read(ex);
        if (r == null) return;

        ObjectNode out = Json.obj();
        out.put("valid", r.result.valid());
        out.set("violations", violations(r.result.violations()));
        out.set("warnings", warnings(r.result.warnings()));
        // hash 只在校验通过时有意义 —— 一个非法查询没有规范形式，也就没有指纹
        Json.putOrNull(out, "queryHash",
                r.result.valid() ? ValidatingQueryService.queryHash(r.result.query()) : null);
        Json.send(ex, 200, out);
    }

    // ------------------------------------------------------------------- ast

    void ast(HttpExchange ex) throws IOException {
        Req r = read(ex);
        if (r == null) return;

        ObjectNode out = Json.obj();
        out.put("ok", r.result.valid());
        out.set("violations", violations(r.result.violations()));
        out.set("warnings", warnings(r.result.warnings()));
        if (r.result.valid()) {
            out.put("queryHash", ValidatingQueryService.queryHash(r.result.query()));
            out.set("ast", AstJson.of(r.result.query(), r.model));
        } else {
            out.putNull("queryHash");
            // 校验没过就没有树。结构趟失败时 AST 压根没建起来，
            // 硬渲染一棵残缺的树只会让人对着错误的结构找原因
            out.putNull("ast");
        }
        Json.send(ex, 200, out);
    }

    // --------------------------------------------------------------- explain

    void explain(HttpExchange ex) throws IOException {
        Req r = read(ex);
        if (r == null) return;

        ObjectNode out = Json.obj();
        out.put("valid", r.result.valid());
        out.set("violations", violations(r.result.violations()));
        out.set("warnings", warnings(r.result.warnings()));

        if (!r.result.valid()) {
            out.putNull("queryHash");
            out.put("rowFilterApplied", false);
            out.putNull("hardenedAst");
            // 校验不过就没有 SQL。不存在「先生成再检查」的顺序 ——
            // 那个顺序一旦成立，就总有人会跳过检查直接拿 SQL
            out.putNull("sql");
            Json.send(ex, 200, out);
            return;
        }

        Query q = r.result.query();
        out.put("queryHash", ValidatingQueryService.queryHash(q));

        // 规范形式：调用方原样的查询，标准化之后写回去。
        // 「把紧凑写法或手敲的 JSON 换成规范形式」是个真实需求，
        // 而协议此前只有读没有写，这个问题答不了
        out.set("canonical", QueryWriter.write(q));

        Query hardened = services.get(r.dialect).harden(q);
        boolean injected = hardened != q;
        out.put("rowFilterApplied", injected);
        // SQL 是从加固后的查询生成的，因此预览里看得见行级安全谓词。
        // 预览如果展示请求原样，使用者恰恰会拿它来确认「行级安全生效了没有」，
        // 而得到一个错误的答案
        out.set("hardenedAst", AstJson.of(hardened, r.model));
        // 加固后的规范形式。与 hardenedAst 同一份内容的两种呈现：
        // 树给人看结构，规范形式给人复制走。
        //
        // 注意它【包含行级安全谓词】—— 与上面那条同一个理由：
        // 这是开发控制台，使用者要拿它确认行级安全到底生效了没有。
        // 生产实现的 Explain 不该这么返回，GetModel 那边也刻意只说 hasRowFilter
        out.set("hardenedCanonical", QueryWriter.write(hardened));

        SqlStatement stmt = executors.get(r.dialect).toSql(hardened, r.model);
        out.set("sql", sql(stmt));
        Json.send(ex, 200, out);
    }

    // ----------------------------------------------------------------- query

    void query(HttpExchange ex) throws IOException {
        Req r = read(ex);
        if (r == null) return;

        if (!r.result.valid()) {
            ObjectNode out = Json.obj();
            out.putNull("queryId");
            out.putNull("queryHash");
            out.put("status", "FAILED");
            List<Violation> vs = r.result.violations();
            out.set("violations", violations(vs));
            // error 是 violations 的第一条 —— 与信封那条不变量一致。
            // 少了它，同一个端点的两条失败路径会给出两种形状：
            // 走这里（控制台自己的校验）没有 error，走 submit 的信封有。
            // 前端要么两边都判、要么在某一条上悄悄读到 undefined
            if (vs.isEmpty()) {
                out.putNull("error");
            } else {
                Violation first = vs.get(0);
                ObjectNode err = out.putObject("error");
                err.put("code", first.code());
                err.put("category", first.category().wire());
                Json.putOrNull(err, "message", first.message());
                Json.putOrNull(err, "target", first.target());
                err.put("retryable", first.retryable());
            }
            out.set("warnings", warnings(r.result.warnings()));
            out.putNull("schema");
            out.putNull("columns");
            // 空的 stats 而不是缺这个键 —— 前端的 QueryResponse 类型里它是必填的，
            // 缺键就得在某处读到 undefined。mock 那边一直发的是 EMPTY_STATS，
            // 真后端不发，于是「mock 下正常、连真后端就炸」
            ObjectNode st = out.putObject("stats");
            st.put("rowCount", 0);
            st.put("truncated", false);
            st.putNull("truncatedBy");
            st.putNull("nextCursor");
            // null = 不知道，不是 0 —— 校验都没过，什么都没扫，但「没扫」
            // 与「扫了 0 字节」也不是一回事
            st.putNull("bytesScanned");
            st.put("elapsedMs", 0);
            out.putNull("sql");
            Json.send(ex, 200, out);
            return;
        }

        if (!catalog.isExecutable(r.model.name())) {
            Json.sendError(ex, 503, "MODEL_NOT_EXECUTABLE",
                    "模型 " + r.model.name() + " 在当前环境下没有可执行的物理表。"
                    + "校验与 SQL 预览仍然可用。先跑 docker compose -f docker/compose.yaml up -d");
            return;
        }

        Query q = r.result.query();
        Query hardened = services.get(r.dialect).harden(q);
        SqlStatement stmt = executors.get(r.dialect).toSql(hardened, r.model);

        // 走完整管道而不是直接调 executor —— 校验、行级安全、幂等是一条
        // 不可绕过的链，绕过一次就等于承认它可以被绕过
        String idem = r.body.hasNonNull("idempotencyKey")
                ? r.body.get("idempotencyKey").asText() : null;
        QueryResponse resp = services.get(r.dialect).submit(new SubmitRequest(q, idem));

        ObjectNode out = Json.obj();
        out.put("queryId", resp.queryId());
        out.put("queryHash", ValidatingQueryService.queryHash(q));
        // 这份结果是按哪一版模型算的。null = 说不出来（模型没有版本），
        // 那时【不能】按模型版本给结果分键。缓存键是 (queryHash, modelVersion)。
        Json.putOrNull(out, "modelVersion", resp.modelVersion());
        out.put("status", resp.status().name());
        out.set("violations", envelopeViolations(resp.violations()));
        out.set("warnings", warnings(r.result.warnings()));
        out.set("sql", sql(stmt));

        QueryResult result = resp.result();
        if (result == null) {
            out.putNull("schema");
            out.putNull("columns");
        } else {
            ArrayNode schema = out.putArray("schema");
            for (ColumnSchema c : result.schema()) {
                ObjectNode n = schema.addObject();
                n.put("name", c.name());
                n.put("kind", c.kind().name().toLowerCase());
                n.put("type", c.type().name().toLowerCase());
                Json.putOrNull(n, "unit", c.unit());
                Json.putOrNull(n, "displayName", c.displayName());
                // decimal 列的精度自述。null 表示【说不清】而不是 0 ——
                // 前端据此决定要不要再舍入，见 docs/semantics.md §3.2
                if (c.scale() == null) n.putNull("scale"); else n.put("scale", c.scale());
                Json.putOrNull(n, "roundingMode", c.roundingMode());
            }
            // 列式，不是行式。schema[i] / columns[i] / select[i] 按下标对齐，
            // 转置交给前端 —— 行式结构会把列名按「行数 × 列数」重复传输
            ArrayNode columns = out.putArray("columns");
            for (Column col : result.columns()) {
                ObjectNode n = columns.addObject();
                ArrayNode vals = n.putArray("values");
                col.values().forEach(vals::add);
                ArrayNode nulls = n.putArray("nulls");
                col.nulls().forEach(nulls::add);
            }
        }

        QueryStats s = resp.stats();
        ObjectNode stats = out.putObject("stats");
        stats.put("rowCount", s.rowCount());
        stats.put("truncated", s.truncated());
        Json.putOrNull(stats, "truncatedBy",
                s.truncatedBy() == null ? null : s.truncatedBy().wire());
        Json.putOrNull(stats, "nextCursor", s.nextCursor());
        // Long 而不是 long：null 表示【不知道扫了多少】。前端据此显示「—」
        // 而不是「0 B」—— 后者会让人以为这是个不花钱的查询
        if (s.bytesScanned() == null) stats.putNull("bytesScanned");
        else stats.put("bytesScanned", s.bytesScanned());
        stats.put("elapsedMs", s.elapsedMs());

        if (resp.error() == null) {
            out.putNull("error");
        } else {
            SqpError e = resp.error();
            ObjectNode n = out.putObject("error");
            n.put("code", e.code());
            n.put("category", e.category().wire());
            Json.putOrNull(n, "message", e.message());
            Json.putOrNull(n, "target", e.target());
            n.put("retryable", e.retryable());
        }
        Json.send(ex, 200, out);
    }

    // --------------------------------------------------------------- compact

    void compact(HttpExchange ex) throws IOException {
        JsonNode body = Json.readBody(ex);
        if (body == null || !body.hasNonNull("model") || !body.hasNonNull("queryString")) {
            Json.sendError(ex, 400, "BAD_REQUEST", "需要 model 与 queryString 两个字段");
            return;
        }
        String modelName = body.get("model").asText();
        String dialect = Params.dialect(body, catalog.defaultDialect(modelName));
        if (catalog.model(dialect, modelName).isEmpty()) {
            Json.sendError(ex, 404, "MODEL_NOT_FOUND", "没有这个模型: " + modelName);
            return;
        }

        CompactResult cr = new CompactParser(catalog.registry(dialect))
                .parse(modelName, body.get("queryString").asText());

        ObjectNode out = Json.obj();
        out.put("ok", cr.valid());
        out.set("violations", violations(cr.violations()));
        if (cr.valid()) {
            out.set("query", cr.canonical());
            // 脱糖后的规范形式再走一次校验，拿到 hash。
            // 紧凑形式与等价规范形式必须产生【相同的 hash】——
            // 这是「紧凑 → 规范是确定性全函数」的可见证据，值得摆到界面上
            ValidationResult vr = new QueryValidator(catalog.registry(dialect))
                    .validate(cr.canonical());
            Json.putOrNull(out, "queryHash",
                    vr.valid() ? ValidatingQueryService.queryHash(vr.query()) : null);
            out.set("warnings", warnings(vr.warnings()));
        } else {
            out.putNull("query");
            out.putNull("queryHash");
            out.set("warnings", Json.arr());
        }
        Json.send(ex, 200, out);
    }

    // ------------------------------------------------------------------ 共用

    /** 一次请求解析出来的四样东西。任何一步失败都已经把响应写出去了。 */
    private record Req(JsonNode body, String dialect, ModelSpec model, ValidationResult result) {}

    private Req read(HttpExchange ex) throws IOException {
        JsonNode body = Json.readBody(ex);
        if (body == null || !body.hasNonNull("query")) {
            Json.sendError(ex, 400, "BAD_REQUEST", "请求体需要一个 query 字段");
            return null;
        }
        JsonNode queryJson = body.get("query");
        if (!queryJson.hasNonNull("model")) {
            Json.sendError(ex, 400, "BAD_REQUEST", "query.model 是必填的");
            return null;
        }
        String modelName = queryJson.get("model").asText();
        String dialect = Params.dialect(body, catalog.defaultDialect(modelName));

        ModelSpec model = catalog.model(dialect, modelName).orElse(null);
        if (model == null) {
            Json.sendError(ex, 404, "MODEL_NOT_FOUND", "没有这个模型: " + modelName);
            return null;
        }

        ValidationResult result = new QueryValidator(catalog.registry(dialect)).validate(queryJson);
        return new Req(body, dialect, model, result);
    }

    private static ArrayNode violations(List<Violation> vs) {
        ArrayNode arr = Json.arr();
        for (Violation v : vs) {
            ObjectNode n = arr.addObject();
            n.put("code", v.code());
            n.put("category", v.category().wire());
            Json.putOrNull(n, "message", v.message());
            // JSON Pointer —— 前端据此把错误定位到具体控件
            Json.putOrNull(n, "target", v.target());
            n.put("retryable", v.retryable());
        }
        return arr;
    }

    /**
     * 信封里的 violations。
     *
     * <p>与上面那个是同一种 JSON 形状，只是来源不同：上面来自控制台自己跑的
     * 校验器（{@code Violation}），这里来自 {@code submit} 的响应信封
     * （{@code SqpError}，多带一个 traceId）。
     *
     * <p>此前这一处是<b>写死的空数组</b>。走到这里时查询确实已经校验通过了，
     * 所以看不出问题 —— 但那是在替信封做假设：真有一天 submit 因为别的原因
     * 判定失败（例如加固之后才暴露的问题），界面会显示 FAILED 而一条原因都没有。
     */
    private static ArrayNode envelopeViolations(List<dev.sqp.api.SqpError> es) {
        ArrayNode arr = Json.arr();
        for (dev.sqp.api.SqpError e : es) {
            ObjectNode n = arr.addObject();
            n.put("code", e.code());
            n.put("category", e.category().wire());
            Json.putOrNull(n, "message", e.message());
            Json.putOrNull(n, "target", e.target());
            n.put("retryable", e.retryable());
        }
        return arr;
    }

    private static ArrayNode warnings(List<ValidationWarning> ws) {
        ArrayNode arr = Json.arr();
        for (ValidationWarning w : ws) {
            ObjectNode n = arr.addObject();
            n.put("code", w.code());
            Json.putOrNull(n, "target", w.target());
            Json.putOrNull(n, "message", w.message());
        }
        return arr;
    }

    /**
     * SQL 与参数<b>分开</b>给。
     *
     * <p>参数的存在本身就是注入免疫的证据 —— 查询里每一个字面量都变成了 {@code ?}。
     * 前端不该把它们拼回文本里显示，那样等于把这个证据擦掉了。
     */
    private static ObjectNode sql(SqlStatement stmt) {
        ObjectNode n = Json.obj();
        n.put("preamble", stmt.preamble());
        n.put("sql", stmt.sql());
        ArrayNode params = n.putArray("parameters");
        List<Object> ps = stmt.parameters();
        for (int i = 0; i < ps.size(); i++) {
            Object v = ps.get(i);
            ObjectNode p = params.addObject();
            p.put("index", i + 1);
            Json.putOrNull(p, "value", v == null ? null : String.valueOf(v));
            p.put("javaType", v == null ? "null"
                    : v instanceof BigDecimal ? "BigDecimal" : v.getClass().getSimpleName());
        }
        n.put("display", stmt.display());
        return n;
    }
}
