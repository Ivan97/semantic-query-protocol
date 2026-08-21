package dev.sqp.console;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import dev.sqp.api.*;
import dev.sqp.meta.FieldSpec;
import dev.sqp.meta.ModelSpec;
import dev.sqp.model.*;
import dev.sqp.validate.ErrorCode;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 筛选器候选值联想。
 *
 * <p><b>整个端点走的是与 {@code /api/query} 完全相同的那条管道</b>：
 * 拼一个只含该维度的 {@link Query}，交给 {@link ValidatingQueryService}。
 * 校验、字段能力、行级安全、参数绑定因此全都自动生效，一样都不用在这里重写。
 *
 * <p>早先不是这样：这里自己拼 SQL，于是守住了 {@code filterable:false}
 * 这一条边界，却漏掉了另外两条 ——
 * <ul>
 *   <li>{@code prefix} 一律做 {@code LIKE 'x%'}，绕过了 {@code allowedOps}。
 *       {@code mobile} 声明的是 {@code ["eq","in"]}、刻意不给前缀匹配，
 *       却能从这个端点一个字符一个字符地把号码全拿出来</li>
 *   <li>完全没有行级安全。一个只该看到自己那家店的 seller，
 *       在这里能拿到全库所有取值</li>
 * </ul>
 *
 * <p>教训是形状问题而不是疏忽：只要这个端点自己拼 SQL，它就永远在那条
 * 「不可绕过的链」之外，漏掉哪一条只是时间问题。让它走管道，
 * 「不可绕过」才是真的。
 */
final class FieldValues {

    private static final int MAX_LIMIT = 200;

    private final Catalog catalog;
    private final Map<String, ValidatingQueryService> services;

    FieldValues(Catalog catalog, Map<String, ValidatingQueryService> services) {
        this.catalog = catalog;
        this.services = services;
    }

    void handle(HttpExchange ex, String modelName, String fieldName) throws IOException {
        String family = Params.dialect(ex, catalog.defaultDialect(modelName));
        ModelSpec model = catalog.model(family, modelName).orElse(null);
        if (model == null) {
            Json.sendError(ex, 404, "MODEL_NOT_FOUND", "没有这个模型: " + modelName);
            return;
        }

        FieldSpec field = model.field(fieldName).orElse(null);
        if (field == null) {
            Json.sendError(ex, 404, "FIELD_NOT_FOUND", "模型里没有这个字段: " + fieldName);
            return;
        }
        if (!field.filterable() || !field.selectable()) {
            Json.sendError(ex, 403, "FIELD_NOT_FILTERABLE",
                    "字段 " + fieldName + " 声明为不可筛选或不可选，因此也不提供候选值 —— "
                    + "否则联想接口会成为字段能力声明的旁路");
            return;
        }
        if (!field.groupable()) {
            // 候选值本质是一次 GROUP BY。不可分组的字段列出「所有取值」
            // 等于把该列整列倒出来，那不是联想
            //
            // 这一条留着是为了给这个端点一个更贴切的 403 与中文说明；
            // 真正的边界在 QueryValidator ——【它此前没有这条检查】，
            // 于是这个 code 曾经是这里手打的一个字符串字面量，
            // 协议里根本没有同名错误码，而 /api/query 那条路完全敞着。
            // 现在它是双语言声明的协议错误码，打错名字会编译不过。
            Json.sendError(ex, 403, ErrorCode.FIELD_NOT_GROUPABLE,
                    "字段 " + fieldName + " 不可分组，无法给出候选值");
            return;
        }

        Map<String, String> params = Params.query(ex);
        String prefix = params.getOrDefault("prefix", "");
        int limit = Params.intOr(params, "limit", 50, MAX_LIMIT);

        // 前缀联想就是 startsWith。字段没声明这个运算符就不该有前缀联想 ——
        // 「联想接口能做的操作不该超过该字段声明允许的操作」
        if (!prefix.isBlank() && !field.allowsOp("startsWith")) {
            Json.sendError(ex, 403, "OP_NOT_ALLOWED_ON_FIELD",
                    "字段 " + fieldName + " 不允许 startsWith（声明为 " + field.allowedOps()
                    + "），因此不提供前缀联想。不带 prefix 可以取整值列表");
            return;
        }

        if (!catalog.isExecutable(modelName)) {
            Json.sendError(ex, 503, "MODEL_NOT_EXECUTABLE",
                    "模型 " + modelName + " 在当前环境下没有可执行的物理表");
            return;
        }

        // 身份来自请求。行级安全据此注入 —— 不给 actor 就等于匿名，
        // 该看到什么由策略决定，不由这个端点决定
        RequestContext context = new RequestContext(
                params.getOrDefault("tenant", "console"),
                params.getOrDefault("actor", "console"),
                "field-values");

        Predicate where = prefix.isBlank() ? null
                : new Predicate.TextMatch(fieldName, TextOp.STARTS_WITH, prefix, null, false);

        // 多取一条用来判断是否被截断 —— 「正好 limit 条」和「还有更多」
        // 是两件事，猜错了用户会以为候选值就这么多
        Query query = new Query(modelName,
                List.of(new Projection.Dimension(fieldName, null, null, null, "value")),
                where,
                List.of(new OrderBy("value", SortDirection.ASC, null)),
                new Page(limit + 1L, null),
                context,
                QueryOptions.UNSET);

        QueryResponse resp = services.get(family).submit(SubmitRequest.of(query));

        if (!resp.succeeded()) {
            SqpError e = resp.errorOpt().orElse(null);
            int status = e == null ? 500 : e.httpStatus();
            Json.sendError(ex, status,
                    e == null ? "INTERNAL" : e.code(),
                    e == null ? "候选值查询失败" : e.message());
            return;
        }

        ObjectNode out = Json.obj();
        ArrayNode values = out.putArray("values");
        QueryResult result = resp.result();
        int found = 0;
        if (result != null && !result.columns().isEmpty()) {
            Column col = result.columns().get(0);
            for (int i = 0; i < col.size(); i++) {
                found++;
                if (found > limit) break;
                ObjectNode n = values.addObject();
                boolean isNull = i < col.nulls().size() && col.nulls().get(i);
                if (isNull) n.putNull("value"); else n.put("value", col.values().get(i));
            }
        }
        out.put("truncated", found > limit);
        Json.send(ex, 200, out);
    }
}
