package dev.sqp.meta;

import dev.sqp.model.Agg;
import dev.sqp.model.FieldKind;
import dev.sqp.model.Fn;
import dev.sqp.model.Literal;
import dev.sqp.model.ValueType;
import dev.sqp.validate.*;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 模型定义 lint。
 *
 * <p>JSON Schema 管形状，lint 管<b>语义</b>：那些形状合法、但配出来根本没法用的模型。
 *
 * <p>最典型的是分区键指向了一个 {@code filterable: false} 的字段 —— schema 挑不出
 * 毛病，但这个模型的<b>每一次查询都会被拒绝</b>：分区约束要求带过滤条件，
 * 字段能力却禁止对它过滤。这类错误在加载期一秒就能发现，留到线上就是
 * 「这个模型怎么查都报错」。
 */
public final class ModelLinter {

    /** 能裁剪分区的运算符。与 {@code QueryValidator.PRUNING_OPS} 保持一致。 */
    private static final Set<String> PRUNING_OPS =
            Set.of("eq", "in", "between", "gt", "gte", "lt", "lte");

    private static final Set<ValueType> TEMPORAL_TYPES =
            Set.of(ValueType.DATE, ValueType.TIMESTAMP);

    /**
     * 中性 JSON 路径的语法子集：{@code $} 起头，一到多段 {@code .标识符}。
     *
     * <p>数组下标与通配符<b>不在闭集里</b>，因为三个引擎对它们的解释并不一致
     * （越界、多值展开各有各的答案）。默认拒绝，将来要支持就补进闭集并写清语义。
     */
    private static final Pattern JSON_PATH =
            Pattern.compile("^\\$(\\.[A-Za-z_][A-Za-z0-9_]*)+$");

    /** 保留参数名，hint 不得与之冲突（紧凑绑定里它们是保留字）。 */
    private static final Set<String> RESERVED_NAMES = Set.of(
            "select", "orderBy", "limit", "cursor", "tenant", "actor", "purpose",
            "waitMs", "timeoutMs", "maxBytesScanned", "echo");

    private ModelLinter() {}

    public record Result(List<Violation> violations, List<ValidationWarning> warnings) {
        public Result {
            violations = List.copyOf(violations == null ? List.of() : violations);
            warnings   = List.copyOf(warnings   == null ? List.of() : warnings);
        }
        public boolean ok() { return violations.isEmpty(); }
    }

    /** 检查模型定义本身。target 用模型内路径，不是查询的 JSON Pointer。 */
    public static Result lint(ModelSpec model) {
        Violations v = new Violations();
        List<ValidationWarning> warnings = new ArrayList<>();

        lintName(model, v);
        lintGrain(model, v);
        lintRelations(model, v, warnings);
        lintRollups(model, v);
        lintFields(model, v);
        lintExpressions(model, v);
        lintOperators(model, v);
        lintPartitions(model, v);
        lintEngine(model, v, warnings);

        return new Result(v.list(), warnings);
    }

    /**
     * 模型名。
     *
     * <p>放在 lint 而不是只放在写入路径上，是因为模型作者该在<b>写的时候</b>知道，
     * 而不是等提交被拒。{@code LintModel} 是他手上唯一的自检工具。
     *
     * <p>规则本身与它的来历见 {@link ModelName} —— 一句话：
     * 「两个模型是不是同一个」不能由存储的排序规则决定。
     */
    private static void lintName(ModelSpec model, Violations v) {
        if (ModelName.isValid(model.name())) return;
        v.add(ErrorCode.MODEL_NAME_INVALID, "name",
              "Model name \"" + model.name() + "\" is not usable as an identity. "
              + "A name must be " + ModelName.RULE + ". Uppercase and accented letters are "
              + "excluded because storage engines disagree about whether they are the same "
              + "name: MySQL's default collation treats \"Trade\" and \"tràde\" as duplicates "
              + "of \"trade\", PostgreSQL treats them as three distinct models — "
              + "and neither reports anything.");
    }

    /**
     * 粒度声明。
     *
     * <p>这里只能查<b>结构</b>：字段存在、是维度、不重复。
     * 「声明的粒度是不是真的唯一」只有拿数据才知道 ——
     * 那一层由 {@code JdbcExecutionTest} 在两个引擎上真跑一遍
     * （{@code GROUP BY grain HAVING COUNT(*) > 1} 必须为空）。
     *
     * <p><b>两层缺一不可</b>：只有结构检查的话，
     * {@code grain: ["city"]} 这种写法完全合法而且完全错 —— 而它会让
     * 后面所有基于粒度的推导跟着错。本仓库为「声明了没人执行」付过太多次代价。
     */
    private static void lintGrain(ModelSpec model, Violations v) {
        // 没声明不告警。与「模型没有 engine 就整体跳过能力检查」同一条原则 ——
        // 缺省是静默的，存量模型不受影响。
        //
        // 一个【永远都响】的告警是噪音，而噪音会让真正该看的告警被忽略。
        // 模型作者该在「声明了 relations 却没有 grain」时才被告知，
        // 那时这条消息才是可行动的。
        if (!model.hasGrain()) return;

        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < model.grain().size(); i++) {
            String name = model.grain().get(i);
            String ptr = "grain[" + i + "]";
            if (!seen.add(name)) {
                v.add(ErrorCode.MODEL_GRAIN_DUPLICATE_FIELD, ptr,
                      "Field \"" + name + "\" appears twice in grain.");
                continue;
            }
            Optional<FieldSpec> fo = model.field(name);
            if (fo.isEmpty()) {
                v.add(ErrorCode.MODEL_GRAIN_FIELD_UNKNOWN, ptr,
                      "grain references \"" + name + "\", which is not a field of model \""
                      + model.name() + "\".");
                continue;
            }
            if (fo.get().kind() == FieldKind.MEASURE) {
                v.add(ErrorCode.MODEL_GRAIN_NOT_A_DIMENSION, ptr,
                      "grain references measure \"" + name + "\". A measure is an aggregated "
                      + "quantity, not a row identity — only dimensions can answer "
                      + "\"what does one row represent\".");
            }
        }
    }

    /**
     * 预聚合表声明。
     *
     * <p>这里查得了<b>结构</b>：表名在、grain 与 measures 非空、grain 是裸维度、
     * measures 指向真实指标、{@code agg} 显式且能上卷且在 {@code allowedAggs} 里。
     *
     * <p>查不了的是<b>那张表本身</b> —— 它不是一个模型，这里没有它的列清单。
     * 尤其查不了那条最要紧的：<b>grain 里的时间字段是不是按基表粒度存的</b>。
     * 预聚合表按月存而模型说它是天，生成的 SQL 完全合法，
     * 每个月的数字被贴到该月第一天上。这是这一层的固有边界，写在
     * {@link Rollup} 的类注释里 —— 与 {@code Relation.foreign} 验不了同源。
     */
    private static void lintRollups(ModelSpec model, Violations v) {
        if (model.physical() == null) return;
        List<Rollup> rollups = model.physical().rollups();

        for (int i = 0; i < rollups.size(); i++) {
            Rollup r = rollups.get(i);
            String base = "physical/rollups/" + i;

            if (r.table() == null || r.table().isBlank()
                    || r.grain().isEmpty() || r.measures().isEmpty()) {
                v.add(ErrorCode.MODEL_ROLLUP_INCOMPLETE, base,
                      "A rollup needs a table, a non-empty grain and at least one measure. "
                      + "Without all three it can never be selected — a declaration that "
                      + "does nothing is worse than no declaration.");
                continue;
            }

            for (int g = 0; g < r.grain().size(); g++) {
                String name = r.grain().get(g);
                String ptr = base + "/grain/" + g;
                Optional<FieldSpec> fo = model.field(name);
                if (fo.isEmpty()) {
                    v.add(ErrorCode.MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN, ptr,
                          "Rollup \"" + r.table() + "\" is grouped by \"" + name
                          + "\", which is not a field of model \"" + model.name() + "\".");
                    continue;
                }
                FieldSpec f = fo.get();
                if (f.kind() == FieldKind.MEASURE) {
                    v.add(ErrorCode.MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION, ptr,
                          "Rollup \"" + r.table() + "\" is grouped by measure \"" + name
                          + "\". A grouping key can only be a dimension.");
                    continue;
                }
                if (f.expr() != null) {
                    v.add(ErrorCode.MODEL_ROLLUP_GRAIN_COMPUTED, ptr,
                          "Rollup \"" + r.table() + "\" is grouped by computed field \""
                          + name + "\". A computed field is derived from other columns, "
                          + "and the rollup table does not have those columns — the generated "
                          + "SQL would reference something that is not there. "
                          + "Rollup grains must be plain fields whose name is the column name.");
                }
            }

            for (int m = 0; m < r.measures().size(); m++) {
                RollupMeasure rm = r.measures().get(m);
                String ptr = base + "/measures/" + m;
                Optional<FieldSpec> fo = model.field(rm.field());
                if (fo.isEmpty()) {
                    v.add(ErrorCode.MODEL_ROLLUP_MEASURE_UNKNOWN, ptr,
                          "Rollup \"" + r.table() + "\" stores \"" + rm.field()
                          + "\", which is not a field of model \"" + model.name() + "\".");
                    continue;
                }
                if (fo.get().kind() != FieldKind.MEASURE) {
                    v.add(ErrorCode.MODEL_ROLLUP_MEASURE_NOT_A_MEASURE, ptr,
                          "Rollup \"" + r.table() + "\" stores \"" + rm.field()
                          + "\" as a measure column, but that field is a dimension.");
                    continue;
                }
                if (rm.agg() == null) {
                    v.add(ErrorCode.MODEL_ROLLUP_AGG_MISSING, ptr + "/agg",
                          "Rollup column \"" + rm.column() + "\" does not say which "
                          + "aggregate it holds. There is no default: whether a column is "
                          + "a sum or a max is something only the author knows, and guessing "
                          + "wrong is silently wrong.");
                    continue;
                }
                if (!rm.agg().rollsUp()) {
                    v.add(ErrorCode.MODEL_ROLLUP_AGG_NOT_ROLLABLE, ptr + "/agg",
                          "Rollup \"" + r.table() + "\" declares \"" + rm.agg().wire()
                          + "\", which cannot be rolled up: averaging averages is not the "
                          + "overall average, and summing per-group distinct counts is not "
                          + "the overall distinct count. Such a column could never be used, "
                          + "and leaving the declaration in place suggests it would be.");
                    continue;
                }
                if (!fo.get().allowedAggs().contains(rm.agg())) {
                    v.add(ErrorCode.MODEL_ROLLUP_AGG_NOT_ALLOWED, ptr + "/agg",
                          "Rollup \"" + r.table() + "\" stores " + rm.agg().wire() + "("
                          + rm.field() + "), but the model does not allow that aggregate on "
                          + "that field — no query can ever ask for it, so the column is dead.");
                }
            }
        }
    }

    /**
     * 关系声明。
     *
     * <p>这里查得了<b>结构</b>：名字不重、目标表在、连接列对在、{@code kind} 显式、
     * {@code on.local} 指向真实字段、字段的 {@code from} 指向真实关系。
     *
     * <p>查不了的是<b>目标表那一侧</b> —— 它不是一个模型，这里没有它的列清单。
     * {@code foreign} 写错了只有执行期才知道。这是这一层的固有边界，
     * 与 {@code expr.bindings} 的内容验不了同源：能验的都验，验不了的写清楚。
     */
    private static void lintRelations(ModelSpec model, Violations v,
                                      List<ValidationWarning> warnings) {
        if (model.physical() == null) return;
        List<Relation> rels = model.physical().relations();
        Set<String> names = new LinkedHashSet<>();

        for (int i = 0; i < rels.size(); i++) {
            Relation r = rels.get(i);
            String ptr = "/physical/relations/" + i;

            if (r.name().isEmpty() || r.table().isEmpty() || r.on().isEmpty()) {
                v.add(ErrorCode.MODEL_RELATION_INCOMPLETE, ptr,
                      "Relation needs a name, a table and at least one join column pair.");
                continue;
            }
            if (!names.add(r.name())) {
                v.add(ErrorCode.MODEL_RELATION_DUPLICATE_NAME, ptr + "/name",
                      "Two relations are both named \"" + r.name() + "\"; "
                      + "field.from points by name, so it cannot resolve.");
            }
            if (r.kind() == null) {
                v.add(ErrorCode.MODEL_RELATION_KIND_MISSING, ptr + "/kind",
                      "Relation \"" + r.name() + "\" must declare kind explicitly "
                      + "(inner | left). inner drops rows when the target table is "
                      + "incomplete — that decision belongs to the model author, "
                      + "not to a default.");
            }
            for (int j = 0; j < r.on().size(); j++) {
                String local = r.on().get(j).local();
                if (model.field(local).isEmpty()) {
                    v.add(ErrorCode.MODEL_RELATION_LOCAL_UNKNOWN, ptr + "/on/" + j + "/local",
                          "Relation \"" + r.name() + "\" joins on \"" + local
                          + "\", which is not a field of this model.");
                }
            }
            if (r.grain().isEmpty()) {
                warnings.add(new ValidationWarning(
                        WarningCode.MODEL_RELATION_GRAIN_UNDECLARED, ptr + "/grain",
                        "Relation \"" + r.name() + "\" declares no target grain, so it is "
                        + "treated as toMany — without knowing what one row of the target "
                        + "represents there is no basis to claim at most one match."));
            }
        }

        for (int i = 0; i < model.fields().size(); i++) {
            FieldSpec f = model.fields().get(i);
            if (f.from() != null && !names.contains(f.from())) {
                v.add(ErrorCode.MODEL_FIELD_FROM_UNKNOWN, "/fields/" + i + "/from",
                      "Field \"" + f.name() + "\" comes from relation \"" + f.from()
                      + "\", which is not declared.");
            }
        }
    }

    private static void lintFields(ModelSpec model, Violations v) {
        Set<String> seen = new HashSet<>();
        Set<String> declaredOps = new HashSet<>();
        for (OperatorSpec o : model.operators()) declaredOps.add(o.name());

        for (int i = 0; i < model.fields().size(); i++) {
            FieldSpec f = model.fields().get(i);
            String p = "/fields/" + i;

            if (!seen.add(f.name())) {
                v.add(ErrorCode.MODEL_DUPLICATE_FIELD, p + "/name",
                      "Duplicate field name \"" + f.name() + "\".");
            }

            if (f.kind() == FieldKind.DIMENSION) {
                if (!f.allowedAggs().isEmpty()) {
                    v.add(ErrorCode.MODEL_AGG_ON_DIMENSION, p + "/allowedAggs",
                          "\"" + f.name() + "\" is a dimension; aggregations do not apply.");
                }
                if (f.defaultAgg() != null) {
                    v.add(ErrorCode.MODEL_AGG_ON_DIMENSION, p + "/defaultAgg",
                          "\"" + f.name() + "\" is a dimension; defaultAgg does not apply.");
                }
            } else {
                if (f.groupable()) {
                    v.add(ErrorCode.MODEL_GROUPABLE_MEASURE, p + "/groupable",
                          "\"" + f.name() + "\" is a measure; it cannot be a grouping key.");
                }
                if (f.selectable() && f.allowedAggs().isEmpty()) {
                    v.add(ErrorCode.MODEL_MEASURE_NOT_AGGREGATABLE, p + "/allowedAggs",
                          "Measure \"" + f.name() + "\" is selectable but declares no allowed "
                          + "aggregation, so it can never be projected.");
                }
                if (f.defaultAgg() != null && !f.allowedAggs().contains(f.defaultAgg())) {
                    List<String> allowed = new ArrayList<>();
                    for (Agg a : f.allowedAggs()) allowed.add(a.wire());
                    Collections.sort(allowed);
                    v.add(ErrorCode.MODEL_DEFAULT_AGG_NOT_ALLOWED, p + "/defaultAgg",
                          "defaultAgg \"" + f.defaultAgg().wire() + "\" is not in allowedAggs "
                          + allowed + ".");
                }
            }

            if (f.temporal() && !TEMPORAL_TYPES.contains(f.type())) {
                v.add(ErrorCode.MODEL_TEMPORAL_TYPE_MISMATCH, p + "/temporal",
                      "\"" + f.name() + "\" is marked temporal but its type is "
                      + f.type().wire() + ".");
            }

            for (String op : new TreeSet<>(f.allowedOps())) {
                if (op.startsWith("x:") && !declaredOps.contains(op)) {
                    v.add(ErrorCode.MODEL_UNDECLARED_EXTENSION_OP, p + "/allowedOps",
                          "Field \"" + f.name() + "\" allows extension operator \"" + op
                          + "\", but the model does not declare it.");
                }
            }
        }
    }

    // --------------------------------------------------------------- 计算字段

    /**
     * 计算字段表达式检查。
     *
     * <p><b>全部在加载期失败，不留到查询期。</b>模型配错了就应当装载不上去 ——
     * 留到查询期意味着「这个模型怎么查都报错」，而报错指向的是调用方的请求，
     * 指错了地方。
     */
    private static void lintExpressions(ModelSpec model, Violations v) {
        Map<String, FieldSpec> byName = new HashMap<>();
        for (FieldSpec f : model.fields()) byName.put(f.name(), f);

        for (int i = 0; i < model.fields().size(); i++) {
            FieldSpec f = model.fields().get(i);
            if (!f.isComputed()) continue;
            String p = "/fields/" + i + "/expr";

            switch (f.expr()) {
                case FieldExpr.Column c -> lintColumn(model, f, c, p, v);
                case FieldExpr.Native n -> lintNative(model, f, n, p, v);
                case FieldExpr.Call c -> {
                    lintCall(model, byName, c, p, v);
                    ValueType got = typeOf(c, byName);
                    if (got != null && got != f.type()) {
                        v.add(ErrorCode.MODEL_EXPR_TYPE_MISMATCH, p,
                              "\"" + f.name() + "\" is declared " + f.type().wire()
                              + " but its expression yields " + got.wire() + ".");
                    }
                }
            }
        }
    }

    /**
     * 列别名：加载期唯一能查的是<b>它有没有绕过分区键</b>。
     *
     * <p>物理列的类型协议这边不知道，所以 {@code type} 对不对验不了 ——
     * 与 {@link FieldExpr.Native} 同样的固有代价。
     *
     * <p>但有一条必须拦：<b>别名指向分区列</b>。分区列要按
     * {@code PartitionKey.format} 做值格式化（语义层的 date → 物理层的
     * yyyyMMdd 字符串），而别名过去就跳过了那一步 —— 生成的 SQL 完全合法、
     * 执行完全成功、<b>一行都查不到</b>。这正是本仓库最在意的那种静默失败，
     * 而且它此前已经以另一种形态出现过一次（方言忘了转格式）。
     */
    private static void lintColumn(ModelSpec model, FieldSpec f, FieldExpr.Column c,
                                   String p, Violations v) {
        if (c.column().isBlank()) {
            v.add(ErrorCode.MODEL_EXPR_COLUMN_INVALID, p + "/column",
                  "\"" + f.name() + "\" aliases a blank column name.");
            return;
        }
        if (model.physical() == null) return;
        for (PartitionKey pk : model.physical().partitionKeys()) {
            String physical = pk.column().isEmpty() ? pk.field() : pk.column();
            if (physical.equals(c.column())) {
                v.add(ErrorCode.MODEL_EXPR_COLUMN_INVALID, p + "/column",
                      "\"" + f.name() + "\" aliases partition column \"" + c.column()
                      + "\" directly. Partition columns need the value formatting declared on "
                      + "the partition key (semantic date -> physical " + pk.format()
                      + "); aliasing skips it, and the query then returns no rows at all "
                      + "while looking completely healthy. Filter through \"" + pk.field()
                      + "\" instead.");
                return;
            }
        }
    }

    /**
     * 逐方言绑定：加载期能查的<b>只有「当前引擎有没有这一份」</b>。
     *
     * <p>片段是不透明 SQL，返回类型、引用了哪些列、里面写了什么，一概验不了。
     * 这不是实现偷懒，是这种形态的固有代价 —— 也正是它应当罕见的理由。
     */
    private static void lintNative(ModelSpec model, FieldSpec f, FieldExpr.Native n,
                                   String p, Violations v) {
        for (Map.Entry<String, String> e : n.bindings().entrySet()) {
            if (e.getValue() == null || e.getValue().isBlank()) {
                v.add(ErrorCode.MODEL_EXPR_BINDING_MISSING, p + "/bindings/" + e.getKey(),
                      "Binding for engine \"" + e.getKey() + "\" is empty.");
            }
        }
        if (!model.hasEngine()) return;   // 没声明引擎就无从判断，与能力检查同一条规矩
        String family = model.engine().family();
        if (!n.bindings().containsKey(family)) {
            v.add(ErrorCode.MODEL_EXPR_BINDING_MISSING, p + "/bindings",
                  "\"" + f.name() + "\" is bound to specific engines "
                  + new TreeSet<>(n.bindings().keySet()) + " and has no binding for \""
                  + family + "\"; this model cannot be loaded on that engine.");
        }
    }

    private static void lintCall(ModelSpec model, Map<String, FieldSpec> byName,
                                 FieldExpr.Call c, String p, Violations v) {
        Fn fn = c.fn();

        if (model.hasEngine()
                && model.engine().support(fn) == CapabilitySupport.UNSUPPORTED) {
            v.add(ErrorCode.MODEL_FUNCTION_NOT_SUPPORTED, p + "/fn",
                  "Engine \"" + model.engine().family() + "\" does not support \""
                  + fn.wire() + "\". Use an engine-specific \"bindings\" expression, "
                  + "or accept that this model does not load on that engine.");
        }
        if (!fn.arityOk(c.args().size())) {
            v.add(ErrorCode.MODEL_FUNCTION_ARITY_MISMATCH, p + "/args",
                  "\"" + fn.wire() + "\" takes " + fn.arityText() + " argument(s), got "
                  + c.args().size() + ".");
            return;   // 元数不对，逐个实参查下去只会连锁报错
        }

        for (int i = 0; i < c.args().size(); i++) {
            String ap = p + "/args/" + i;
            lintArg(model, byName, c.args().get(i), fn.ruleAt(i), fn, ap, v);
            if (c.args().get(i) instanceof FieldExpr.Call nested) {
                lintCall(model, byName, nested, ap, v);
            }
        }

        // coalesce 是闭集里唯一的多态函数：各分支类型不一致的话，
        // 结果列的类型就随数据而变 —— 那是没人会来报障的那种错
        if (fn.ret() == Fn.Ret.FIRST_ARG) {
            ValueType first = typeOf(c.args().get(0), byName);
            for (int i = 1; i < c.args().size(); i++) {
                ValueType t = typeOf(c.args().get(i), byName);
                if (first != null && t != null && t != first) {
                    v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p + "/args/" + i,
                          "\"" + fn.wire() + "\" arguments must all have the same type; "
                          + "argument 0 is " + first.wire() + " but argument " + i
                          + " is " + t.wire() + ".");
                }
            }
        }
    }

    private static void lintArg(ModelSpec model, Map<String, FieldSpec> byName,
                                FieldExpr.Arg a, Fn.ArgRule rule, Fn fn,
                                String p, Violations v) {
        if (a instanceof FieldExpr.FieldRef ref) {
            FieldSpec target = byName.get(ref.field());
            if (target == null) {
                v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                      "References unknown field \"" + ref.field() + "\".");
            } else if (target.isComputed()) {
                // 计算字段引用计算字段就会有环。默认拒绝，于是环不可能存在；
                // 嵌套用嵌套的调用表达，表达力没有损失
                v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                      "References computed field \"" + ref.field() + "\"; a computed field may "
                      + "only be built from physical fields. Nest the call instead.");
            }
            if (rule != Fn.ArgRule.FIELD && rule != Fn.ArgRule.ANY) {
                v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                      "\"" + fn.wire() + "\" requires a constant here, not a field reference.");
            }
            return;
        }
        if (a instanceof FieldExpr.Call) {
            if (rule != Fn.ArgRule.ANY) {
                v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                      "\"" + fn.wire() + "\" does not accept a nested call here.");
            }
            return;
        }

        Literal lit = ((FieldExpr.Const) a).value();
        if (rule == Fn.ArgRule.FIELD) {
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  "\"" + fn.wire() + "\" requires a field reference here, not a constant.");
            return;
        }
        switch (rule) {
            case CONST_STRING, CONST_JSON_PATH -> {
                if (!(lit instanceof Literal.Str str)) {
                    v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                          "\"" + fn.wire() + "\" requires a string constant here.");
                } else if (rule == Fn.ArgRule.CONST_JSON_PATH
                        && !JSON_PATH.matcher(str.v()).matches()) {
                    v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                          "JSON path \"" + str.v() + "\" is outside the neutral subset "
                          + "$.name(.name)* — array indexes and wildcards are not portable.");
                }
            }
            case CONST_POSITIVE_INT, CONST_NON_NEGATIVE_INT -> {
                if (!(lit instanceof Literal.Int64 n)) {
                    v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                          "\"" + fn.wire() + "\" requires an int constant here.");
                } else {
                    long floor = rule == Fn.ArgRule.CONST_POSITIVE_INT ? 1 : 0;
                    if (n.v() < floor) {
                        v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                              "\"" + fn.wire() + "\" argument must be >= " + floor
                              + ", got " + n.v() + ".");
                    }
                }
            }
            case ANY, FIELD -> { }
        }

        // 模型常量会被内联进 SQL 文本（见 SqlBuilder 对这一点的说明），
        // 所以这里对字符常量再加一道字符白名单 —— 转义正确不该是唯一的防线
        if (lit instanceof Literal.Str str && !safeConstant(str.v())) {
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  "String constant contains a quote, a backslash or a control character; "
                  + "model constants are inlined into SQL text and must not carry them.");
        }
    }

    private static boolean safeConstant(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\'' || ch == '"' || ch == '\\' || ch < 0x20 || ch == 0x7f) return false;
        }
        return true;
    }

    /** 表达式的产出类型；推不出来（引用了未知字段）时返回 null，让别的规则去报。 */
    private static ValueType typeOf(FieldExpr.Arg a, Map<String, FieldSpec> byName) {
        if (a instanceof FieldExpr.FieldRef ref) {
            FieldSpec f = byName.get(ref.field());
            return f == null ? null : f.type();
        }
        if (a instanceof FieldExpr.Const c) return typeOfLiteral(c.value());
        FieldExpr.Call call = (FieldExpr.Call) a;
        if (call.fn().ret() == Fn.Ret.STRING) return ValueType.STRING;
        return call.args().isEmpty() ? null : typeOf(call.args().get(0), byName);
    }

    private static ValueType typeOfLiteral(Literal l) {
        return switch (l) {
            case Literal.Str ignored -> ValueType.STRING;
            case Literal.Int64 ignored -> ValueType.INT;
            case Literal.Decimal ignored -> ValueType.DECIMAL;
            case Literal.Bool ignored -> ValueType.BOOL;
            case Literal.Date ignored -> ValueType.DATE;
            case Literal.Timestamp ignored -> ValueType.TIMESTAMP;
            case Literal.Null ignored -> ValueType.NULL;
            case Literal.Relative ignored -> ValueType.RELATIVE;
        };
    }

    private static void lintOperators(ModelSpec model, Violations v) {
        for (int i = 0; i < model.operators().size(); i++) {
            OperatorSpec o = model.operators().get(i);
            if (!o.valueTypes().isEmpty() && o.valueTypes().size() != o.arity()) {
                v.add(ErrorCode.MODEL_OPERATOR_ARITY_MISMATCH, "/operators/" + i + "/valueTypes",
                      "Operator \"" + o.name() + "\" declares arity " + o.arity()
                      + " but lists " + o.valueTypes().size() + " value type(s).");
            }
        }
    }

    private static void lintPartitions(ModelSpec model, Violations v) {
        if (model.physical() == null) return;
        Map<String, FieldSpec> byName = new HashMap<>();
        for (FieldSpec f : model.fields()) byName.put(f.name(), f);

        List<PartitionKey> keys = model.physical().partitionKeys();
        for (int i = 0; i < keys.size(); i++) {
            PartitionKey pk = keys.get(i);
            String p = "/physical/partitionKeys/" + i;
            FieldSpec spec = byName.get(pk.field());
            if (spec == null) {
                v.add(ErrorCode.MODEL_PARTITION_FIELD_UNKNOWN, p + "/field",
                      "Partition key references unknown field \"" + pk.field() + "\".");
                continue;
            }
            // 分区键指向的必须是【物理列】。计算字段没有一个可以裁剪的列可言，
            // 而分区裁剪恰恰是靠「打在分区列上的谓词」成立的
            if (spec.isComputed()) {
                v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, p + "/field",
                      "Partition key \"" + pk.field() + "\" points at a computed field; "
                      + "partition pruning needs a physical column.");
                continue;
            }
            if (!pk.required()) continue;

            // 关键检查：必需分区键必须真的能被过滤，否则这个模型查不了
            if (!spec.filterable()) {
                v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, p + "/field",
                      "Partition key \"" + pk.field() + "\" is required but the field is not "
                      + "filterable — every query against this model would be rejected.");
            } else if (Collections.disjoint(spec.allowedOps(), PRUNING_OPS)) {
                v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, p + "/field",
                      "Partition key \"" + pk.field() + "\" is required but none of its allowedOps "
                      + new TreeSet<>(spec.allowedOps()) + " can prune a partition (need one of "
                      + new TreeSet<>(PRUNING_OPS) + ").");
            }
        }
    }

    private static void lintEngine(ModelSpec model, Violations v, List<ValidationWarning> warnings) {
        if (!model.hasEngine()) return;
        EngineSpec e = model.engine();

        List<String> missing = new ArrayList<>();
        for (Capability c : Capability.values()) {
            if (!e.capabilities().containsKey(c)) missing.add(c.wire());
        }
        if (!missing.isEmpty()) {
            Collections.sort(missing);
            warnings.add(new ValidationWarning(WarningCode.MODEL_CAPABILITY_INCOMPLETE,
                    "/engine/capabilities",
                    "Engine \"" + e.family() + "\" does not declare " + missing
                    + "; they default to unsupported."));
        }

        for (int i = 0; i < e.hints().size(); i++) {
            HintSpec h = e.hints().get(i);
            String p = "/engine/hints/" + i;
            if (RESERVED_NAMES.contains(h.name())) {
                v.add(ErrorCode.MODEL_HINT_NAME_RESERVED, p + "/name",
                      "Hint name \"" + h.name() + "\" collides with a reserved parameter name.");
            }
            if (!"int".equals(h.type()) && (h.min() != null || h.max() != null)) {
                v.add(ErrorCode.MODEL_HINT_RANGE_ON_NON_INT, p + "/type",
                      "Hint \"" + h.name() + "\" declares min/max but its type is " + h.type() + ".");
            }
            if (!"string".equals(h.type()) && !h.values().isEmpty()) {
                v.add(ErrorCode.MODEL_HINT_VALUES_ON_NON_STRING, p + "/type",
                      "Hint \"" + h.name() + "\" declares values but its type is " + h.type() + ".");
            }
            if (h.min() != null && h.max() != null && h.min() > h.max()) {
                v.add(ErrorCode.MODEL_HINT_RANGE_INVERTED, p + "/min",
                      "Hint \"" + h.name() + "\" has min " + h.min() + " greater than max "
                      + h.max() + ".");
            }
        }
    }
}
