package dev.sqp.validate;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sqp.json.Ptr;
import dev.sqp.json.QueryReader;
import dev.sqp.meta.*;
import dev.sqp.model.*;

import java.util.*;

/**
 * 查询校验器。
 *
 * <p>两趟：
 * <ol>
 *   <li><b>结构</b>（{@link QueryReader}）—— 能不能构造出合法的 DTO。
 *       不需要模型元数据。</li>
 *   <li><b>语义</b>（本类）—— 字段是否存在、运算符是否被允许、类型是否匹配、
 *       是否越过资源上限。需要模型元数据。</li>
 * </ol>
 *
 * <p>结构趟一旦报错就不再跑语义趟：此时 DTO 树可能是残缺的，
 * 由遍历路径推导出的 JSON Pointer 会与原始请求对不上，
 * 报出来的位置反而误导人。宁可少报，不可报错位置。
 *
 * <p>JSON Pointer 由遍历路径推导，而不是让 DTO 携带源位置 ——
 * DTO 树的形状与 JSON 完全同构，路径可重建，领域模型因此保持干净。
 */
public final class QueryValidator {

    /** 中和性运算符名。即便落在扩展命名空间下也一律拒绝注册与使用。 */
    private static final Set<String> RESERVED_OP_SUFFIXES =
            Set.of("alwaystrue", "alwaysfalse", "true", "false", "noop", "any");

    private final ModelRegistry registry;

    public QueryValidator(ModelRegistry registry) { this.registry = registry; }

    // ------------------------------------------------------------- entrypoint

    /** 从规范形式 JSON 校验。 */
    public ValidationResult validate(JsonNode canonicalJson) {
        Violations v = new Violations();
        Query q = new QueryReader(v).read(canonicalJson);
        if (!v.isEmpty() || q == null) return ValidationResult.failed(v.list());
        return validate(q);
    }

    /** 从已构造的 DTO 校验（gRPC 绑定走这条路）。 */
    public ValidationResult validate(Query q) {
        Violations v = new Violations();
        List<ValidationWarning> warnings = new ArrayList<>();

        Optional<ModelSpec> found = registry.get(q.model());
        if (found.isEmpty()) {
            v.add(ErrorCode.MODEL_NOT_FOUND, Ptr.key(Ptr.ROOT, "model"),
                  "Unknown model \"" + q.model() + "\".");
            return ValidationResult.failed(v.list());
        }
        ModelSpec model = found.get();

        checkContext(q, v);
        Set<String> aliases = checkSelect(q, model, v);
        if (q.where() != null) {
            checkPredicate(q.where(), model, Ptr.key(Ptr.ROOT, "where"), v);
            checkAggregationLevels(q, model, v);
        }
        checkOrderBy(q, aliases, v);
        checkLimits(q, model, v);

        // 引擎能力检查。模型未声明 engine 时整体跳过 —— 存量模型不受影响。
        checkCompare(q, model, v);
        if (model.hasEngine()) checkCapabilities(q, model.engine(), v, warnings);

        checkFanout(q, model, warnings);
        checkPartitions(q, model, v);
        checkHints(q, model, v);

        return v.isEmpty() ? ValidationResult.ok(q, warnings)
                           : ValidationResult.failed(v.list(), warnings);
    }

    // ----------------------------------------------------------- 执行提示

    /**
     * hint 白名单校验。<b>未声明即拒绝</b> —— 与能力检查同一条默认。
     *
     * <p>模型没有引擎画像时，任何 hint 都是未声明的，一律拒绝。这是刻意的：
     * hint 的默认必须永远是拒绝，否则自由透传就从后门溜回来了。
     */
    private void checkHints(Query q, ModelSpec model, Violations v) {
        Map<String, HintValue> hints = q.options().hints();
        if (hints.isEmpty()) return;

        String base = Ptr.key(Ptr.key(Ptr.ROOT, "options"), "hints");
        for (Map.Entry<String, HintValue> e : hints.entrySet()) {
            String name = e.getKey();
            HintValue val = e.getValue();
            String ptr = Ptr.key(base, name);

            HintSpec spec = model.hasEngine() ? model.engine().hint(name) : null;
            if (spec == null) {
                v.add(ErrorCode.HINT_NOT_DECLARED, ptr,
                      "Hint \"" + name + "\" is not declared by the engine profile. "
                      + "Engine-native names are never accepted; use a declared neutral name.");
                continue;
            }
            if (!spec.typeMatches(val)) {
                v.add(ErrorCode.HINT_TYPE_MISMATCH, ptr,
                      "Hint \"" + name + "\" expects " + spec.type() + ", got " + val.typeName() + ".");
                continue;
            }
            if (val instanceof HintValue.Int64 i) {
                if (spec.min() != null && i.v() < spec.min()) {
                    v.add(ErrorCode.HINT_OUT_OF_RANGE, ptr,
                          "Hint \"" + name + "\" must be >= " + spec.min() + ", got " + i.v() + ".");
                } else if (spec.max() != null && i.v() > spec.max()) {
                    v.add(ErrorCode.HINT_OUT_OF_RANGE, ptr,
                          "Hint \"" + name + "\" must be <= " + spec.max() + ", got " + i.v() + ".");
                }
            } else if (val instanceof HintValue.Str str
                       && !spec.values().isEmpty() && !spec.values().contains(str.v())) {
                v.add(ErrorCode.HINT_OUT_OF_RANGE, ptr,
                      "Hint \"" + name + "\" must be one of " + spec.values() + ", got \"" + str.v() + "\".");
            }
        }
    }

    // ----------------------------------------------------------- 扇出

    /**
     * 一对多关系会放大聚合 —— 结果不是<b>错的</b>，是<b>不可加的</b>。
     *
     * <p>实测（`hotel_trade` × `trade_tag`，两个引擎逐值相同）：按标签分组得到
     * business 3000 / late 1900 / coupon 1600，<b>每一行单看都完全正确</b>，
     * 但它们的和是 6500，而打过标签的订单去重后只有 4300。
     * 错的只有「把它们加起来」—— 而那正是前端最自然的动作
     * （图表总计、小计行）。
     *
     * <p>所以是<b>告警而不是拒绝</b>：调用方要的那些行本身没问题。
     * 「一定错」的那些情形已经被 {@link Fanout} 通过半连接改写和 join 消除
     * 消掉了，剩下的只有这一种。
     *
     * <p>没有度量就不发：全是维度时每一行是一个独立分组，没有数字被放大。
     *
     * <p>判定走 {@link Fanout#plan} —— 与 SQL 生成器<b>同一份实现</b>。
     * 两边各写一份的话，校验器说「会放大」而生成器改写成了半连接（或反过来），
     * 告警就成了噪音或者漏报。
     */
    private void checkFanout(Query q, ModelSpec model, List<ValidationWarning> warnings) {
        boolean hasMeasure = q.select().stream().anyMatch(p -> p instanceof Projection.Measure);
        if (!hasMeasure) return;

        Fanout.Plan plan = Fanout.plan(q, model);
        for (String name : plan.fanningOut()) {
            warnings.add(new ValidationWarning(WarningCode.FANOUT_RISK, fanoutTarget(q, model, name),
                    "Relation \"" + name + "\" is to-many, so joining it repeats fact rows: "
                    + "each returned row is correct, but the measures are no longer additive "
                    + "across rows — a total or subtotal computed from them will be inflated."));
        }
    }

    /** 指到第一个来自该关系的投影；只在谓词里用到时指 where。 */
    private static String fanoutTarget(Query q, ModelSpec model, String relation) {
        String base = Ptr.key(Ptr.ROOT, "select");
        for (int i = 0; i < q.select().size(); i++) {
            if (q.select().get(i) instanceof Projection.Dimension d
                    && model.field(d.field()).map(FieldSpec::from)
                            .filter(relation::equals).isPresent()) {
                return Ptr.key(Ptr.idx(base, i), "field");
            }
        }
        return Ptr.key(Ptr.ROOT, "where");
    }

    // ----------------------------------------------------------- 分区裁剪

    /** 能裁剪分区的运算符。ne / notIn / isNull / like 都不算 —— 它们不缩小扫描范围。 */
    private static final Set<String> PRUNING_OPS =
            Set.of("eq", "in", "between", "gt", "gte", "lt", "lte");

    /**
     * 必需分区键必须被谓词覆盖，否则拒绝。
     *
     * <p>在协议层挡住，而不是让它跑起来扫几个 PB。这跟 {@code maxBytesScanned}
     * 互补：后者是事后闸门，前者是事前拒绝。
     */
    private void checkPartitions(Query q, ModelSpec model, Violations v) {
        if (model.physical() == null) return;
        String target = Ptr.key(Ptr.ROOT, "where");
        for (PartitionKey pk : model.physical().requiredKeys()) {
            if (!covers(q.where(), pk.field())) {
                v.add(ErrorCode.PARTITION_FILTER_REQUIRED, target,
                      "Model \"" + model.name() + "\" requires a pruning filter on partition field \""
                      + pk.field() + "\". Accepted operators: " + new TreeSet<>(PRUNING_OPS) + ".");
            }
        }
    }

    /**
     * 谓词树是否「覆盖」某个字段，即能否据此裁剪分区。
     *
     * <ul>
     *   <li>{@code AND} —— 任一子句覆盖即覆盖</li>
     *   <li>{@code OR} —— <b>所有</b>子句都覆盖才覆盖（有一支不限定就得全扫）</li>
     *   <li>{@code NOT} —— 一律不覆盖，取反不缩小范围</li>
     * </ul>
     *
     * <p>OR 那条最容易写错：{@code A OR B} 里只有 A 带分区谓词，
     * 引擎仍然要扫 B 覆盖的全部分区。
     */
    public static boolean covers(Predicate p, String field) {
        if (p == null) return false;
        return switch (p) {
            case Predicate.And a -> a.operands().stream().anyMatch(c -> covers(c, field));
            case Predicate.Or o -> !o.operands().isEmpty()
                    && o.operands().stream().allMatch(c -> covers(c, field));
            case Predicate.Not n -> false;
            case Predicate.Leaf l -> l.field().equals(field) && PRUNING_OPS.contains(l.opName());
        };
    }

    // ------------------------------------------------------------- 同环比

    /**
     * 同环比必须有一个<b>可平移的时间边界</b>，而且只能有一个。
     *
     * <h2>为什么这是校验期的事</h2>
     *
     * <p>同环比的做法是把查询的时间过滤按 offset 平移一份再扫一遍。
     * 查询里没有任何时间边界时，平移的是空气 —— 两期扫的<b>是同一批行</b>，
     * {@code ratio} 恒等于 1、{@code delta} 恒等于 0。
     *
     * <p>那不是「算不出来」，是<b>算出了一个看着完全正常的错答案</b> ——
     * 这个仓库反复对付的正是这一类。所以在校验期拒，不留到执行期。
     *
     * <h2>为什么多个时间字段也要拒</h2>
     *
     * <p>「下单时间」和「入住时间」都被限定时，平移哪一个是<b>两个不同的问题</b>。
     * 挑一个是在替调用方做决定，而挑错的代价同样是一份看着正常的错结果。
     *
     * <p>与 {@code AmbiguousMeasureException} 同一条裁决：说不清就报错，别猜。
     *
     * <h2>复用分区裁剪那份判定</h2>
     *
     * <p>「谓词树有没有限定这个字段」这个问题，分区约束已经回答过一次
     * （{@link #covers}）。<b>在这里重写一遍就等于给自己埋一个两处规则漂移的洞</b> ——
     * 比如 OR 那条（有一支不限定就不算覆盖）写错一处，两个检查的结论就不一样。
     */
    private void checkCompare(Query q, ModelSpec model, Violations v) {
        String selBase = Ptr.key(Ptr.ROOT, "select");
        List<String> bounded = boundedTemporalFields(q, model);

        for (int i = 0; i < q.select().size(); i++) {
            if (!(q.select().get(i) instanceof Projection.Measure m) || m.compare() == null) {
                continue;
            }
            String target = Ptr.key(Ptr.idx(selBase, i), "compare");
            if (bounded.isEmpty()) {
                v.add(ErrorCode.COMPARE_REQUIRES_TIME_BOUND, target,
                      "compare needs a time bound to shift: no temporal field of model \""
                      + model.name() + "\" is constrained by the filter. "
                      + "Without one, both periods scan the same rows and the comparison "
                      + "is meaningless (ratio would always be 1).");
            } else if (bounded.size() > 1) {
                v.add(ErrorCode.COMPARE_TIME_AXIS_AMBIGUOUS, target,
                      "compare cannot tell which time axis to shift: " + bounded
                      + " are all constrained by the filter. Constrain exactly one.");
            }
        }
    }

    /** 被过滤限定住的时间字段。顺序按模型里的字段顺序，好让报错信息稳定。 */
    private static List<String> boundedTemporalFields(Query q, ModelSpec model) {
        List<String> out = new ArrayList<>();
        for (FieldSpec f : model.fields()) {
            if (f.temporal() && covers(q.where(), f.name())) out.add(f.name());
        }
        return out;
    }

    // ----------------------------------------------------------- 引擎能力

    /**
     * 三态能力检查。
     *
     * <p>native 放行；emulated 放行并发 warning；unsupported 拒绝。
     * <b>没有第四种「静默降级」</b> —— 引擎自作主张地换一个近似实现，
     * 是最难查的一类 bug：结果悄悄不对，没人会来报障。
     */
    private void checkCapabilities(Query q, EngineSpec engine,
                                   Violations v, List<ValidationWarning> warnings) {
        String selBase = Ptr.key(Ptr.ROOT, "select");
        for (int i = 0; i < q.select().size(); i++) {
            String ptr = Ptr.idx(selBase, i);
            switch (q.select().get(i)) {
                case Projection.Dimension d -> {
                    if (d.fill() != null)
                        require(engine, Capability.TIME_FILL, Ptr.key(ptr, "fill"), v, warnings);
                }
                case Projection.Measure m -> {
                    if (m.where() != null) {
                        require(engine, Capability.FILTERED_MEASURE, Ptr.key(ptr, "where"), v, warnings);
                        capPredicate(m.where(), engine, Ptr.key(ptr, "where"), v, warnings);
                    }
                    if (m.compare() != null)
                        require(engine, Capability.COMPARE_PERIOD, Ptr.key(ptr, "compare"), v, warnings);
                    if (m.scope() == Scope.ALL)
                        require(engine, Capability.SCOPE_ALL, Ptr.key(ptr, "scope"), v, warnings);
                }
            }
        }

        String obBase = Ptr.key(Ptr.ROOT, "orderBy");
        for (int i = 0; i < q.orderBy().size(); i++) {
            if (q.orderBy().get(i).nulls() != null)
                require(engine, Capability.NULLS_ORDERING,
                        Ptr.key(Ptr.idx(obBase, i), "nulls"), v, warnings);
        }

        if (q.page().cursor() != null && !q.page().cursor().isBlank())
            require(engine, Capability.CURSOR_PAGINATION,
                    Ptr.key(Ptr.key(Ptr.ROOT, "page"), "cursor"), v, warnings);

        if (q.where() != null)
            capPredicate(q.where(), engine, Ptr.key(Ptr.ROOT, "where"), v, warnings);
    }

    private void capPredicate(Predicate p, EngineSpec engine, String ptr,
                              Violations v, List<ValidationWarning> warnings) {
        switch (p) {
            case Predicate.And a -> {
                for (int i = 0; i < a.operands().size(); i++)
                    capPredicate(a.operands().get(i), engine,
                            Ptr.idx(Ptr.key(ptr, "operands"), i), v, warnings);
            }
            case Predicate.Or o -> {
                require(engine, Capability.OR_PREDICATE, Ptr.key(ptr, "type"), v, warnings);
                for (int i = 0; i < o.operands().size(); i++)
                    capPredicate(o.operands().get(i), engine,
                            Ptr.idx(Ptr.key(ptr, "operands"), i), v, warnings);
            }
            case Predicate.Not n -> {
                require(engine, Capability.NOT_PREDICATE, Ptr.key(ptr, "type"), v, warnings);
                capPredicate(n.operand(), engine, Ptr.key(ptr, "operand"), v, warnings);
            }
            case Predicate.TextMatch t -> {
                if (t.ignoreCase())
                    require(engine, Capability.CASE_INSENSITIVE_MATCH,
                            Ptr.key(ptr, "ignoreCase"), v, warnings);
            }
            default -> { /* 其余叶子无能力要求 */ }
        }
    }

    private void require(EngineSpec engine, Capability cap, String target,
                         Violations v, List<ValidationWarning> warnings) {
        switch (engine.support(cap)) {
            case NATIVE -> { /* 直接下推 */ }
            case EMULATED -> warnings.add(new ValidationWarning(
                    WarningCode.CAPABILITY_EMULATED, target,
                    "Engine \"" + engine.family() + "\" does not support \"" + cap.wire()
                    + "\" natively; an equivalent emulation will be used."));
            case UNSUPPORTED -> v.add(ErrorCode.CAPABILITY_NOT_SUPPORTED, target,
                    "Engine \"" + engine.family() + "\" does not support \"" + cap.wire()
                    + "\". Declare it in the engine profile if the engine can do it.");
        }
    }

    // ---------------------------------------------------------------- context

    private void checkContext(Query q, Violations v) {
        String base = Ptr.key(Ptr.ROOT, "context");
        RequestContext c = q.context();
        if (c == null) {
            v.add(ErrorCode.CONTEXT_REQUIRED, base, "context is required.");
            return;
        }
        if (isBlank(c.tenant()))  v.add(ErrorCode.CONTEXT_REQUIRED, Ptr.key(base, "tenant"),  "context.tenant is required.");
        if (isBlank(c.actor()))   v.add(ErrorCode.CONTEXT_REQUIRED, Ptr.key(base, "actor"),   "context.actor is required.");
        if (isBlank(c.purpose())) v.add(ErrorCode.CONTEXT_REQUIRED, Ptr.key(base, "purpose"), "context.purpose is required.");
    }

    // ----------------------------------------------------------------- select

    private Set<String> checkSelect(Query q, ModelSpec model, Violations v) {
        String base = Ptr.key(Ptr.ROOT, "select");
        Set<String> aliases = new LinkedHashSet<>();

        if (q.select().isEmpty()) {
            v.add(ErrorCode.SELECT_EMPTY, base, "select must contain at least one projection.");
            return aliases;
        }

        for (int i = 0; i < q.select().size(); i++) {
            Projection p = q.select().get(i);
            String ptr = Ptr.idx(base, i);

            // 不 return：空别名与重复别名是各自独立的问题，一次报全
            if (p.as().isEmpty()) {
                v.add(ErrorCode.ALIAS_EMPTY, Ptr.key(ptr, "as"),
                      "Output alias is empty. Omit \"as\" to inherit the field name; "
                      + "an explicit empty alias is not a name — MySQL yields an unnamed "
                      + "column while Postgres rejects it outright.");
            }
            if (!aliases.add(p.as())) {
                v.add(ErrorCode.DUPLICATE_ALIAS, Ptr.key(ptr, "as"),
                      "Duplicate output alias \"" + p.as() + "\".");
            }

            switch (p) {
                case Projection.Dimension d -> checkDimension(d, model, ptr, v);
                case Projection.Measure  m -> checkMeasure(m, model, ptr, v);
            }
        }
        return aliases;
    }

    private void checkDimension(Projection.Dimension d, ModelSpec model, String ptr, Violations v) {
        Optional<FieldSpec> fo = model.field(d.field());
        if (fo.isEmpty()) {
            v.add(ErrorCode.FIELD_NOT_FOUND, Ptr.key(ptr, "field"),
                  "Field \"" + d.field() + "\" is not defined in model \"" + model.name() + "\".");
            return;
        }
        FieldSpec f = fo.get();
        if (!f.selectable()) {
            v.add(ErrorCode.FIELD_NOT_SELECTABLE, Ptr.key(ptr, "field"),
                  "Field \"" + f.name() + "\" is not selectable.");
            return;
        }
        if (f.kind() != FieldKind.DIMENSION) {
            v.add(ErrorCode.KIND_MISMATCH, Ptr.key(ptr, "field"),
                  "\"" + f.name() + "\" is a measure; use a measure projection.");
            return;
        }
        // 投影一个维度【就是】按它分组 —— 协议里没有不聚合的模式，
        // SqlBuilder 会把每个维度投影原样放进 GROUP BY。
        //
        // 这条检查此前不存在，于是 groupable 声明了却没有任何人执行：
        // 模型把手机号标成不可分组来防枚举，而一次普通投影就绕过去了。
        // 「声明了没人执行」比没声明更糟 —— 它让人以为有防线。
        //
        // 不 return：粒度那条是另一个独立问题，一次报全部问题比逼调用方
        // 来回试两次好。selectable / kind 那两条 return 是因为它们一旦不成立，
        // 后面的检查就无从谈起。
        if (!f.groupable()) {
            v.add(ErrorCode.FIELD_NOT_GROUPABLE, Ptr.key(ptr, "field"),
                  "Dimension \"" + f.name() + "\" is not groupable. Projecting a dimension "
                  + "makes it a grouping key — this protocol has no non-aggregating mode — "
                  + "so a non-groupable dimension cannot appear in select. "
                  + "It may still be usable in filters.");
        }
        if (d.granularity() != null && !f.temporal()) {
            v.add(ErrorCode.GRANULARITY_ON_NON_TEMPORAL, Ptr.key(ptr, "granularity"),
                  "Granularity is only applicable to temporal fields; \"" + f.name() + "\" is not temporal.");
        }
        if (d.datePart() != null && !f.temporal()) {
            v.add(ErrorCode.DATE_PART_ON_NON_TEMPORAL, Ptr.key(ptr, "datePart"),
                  "datePart is only applicable to temporal fields; \"" + f.name() + "\" is not temporal.");
        }
        if (d.datePart() == DatePart.HOUR_OF_DAY && f.temporal()
                && f.type() != ValueType.TIMESTAMP) {
            v.add(ErrorCode.DATE_PART_REQUIRES_TIMESTAMP, Ptr.key(ptr, "datePart"),
                  "datePart \"hourOfDay\" needs a timestamp; field \"" + f.name()
                  + "\" is declared as " + f.type().wire() + ", which carries no time of day. "
                  + "Every row would land in hour 0 — a result that looks like real data.");
        }
        // 互斥。不 return —— 上面几条是各自独立的问题，一次报全比逐条挤牙膏有用
        if (d.datePart() != null && d.granularity() != null) {
            v.add(ErrorCode.DATE_PART_WITH_GRANULARITY, Ptr.key(ptr, "datePart"),
                  "granularity and datePart are mutually exclusive on dimension \"" + f.name()
                  + "\". granularity truncates (month -> 2026-01-01, keeps the year); datePart "
                  + "extracts (monthOfYear -> 1, drops the year). Pick the one you meant.");
        }
    }

    private void checkMeasure(Projection.Measure m, ModelSpec model, String ptr, Violations v) {
        Optional<FieldSpec> fo = model.field(m.measure());
        if (fo.isEmpty()) {
            v.add(ErrorCode.FIELD_NOT_FOUND, Ptr.key(ptr, "measure"),
                  "Measure \"" + m.measure() + "\" is not defined in model \"" + model.name() + "\".");
            return;
        }
        FieldSpec f = fo.get();
        if (!f.selectable()) {
            v.add(ErrorCode.FIELD_NOT_SELECTABLE, Ptr.key(ptr, "measure"),
                  "Measure \"" + f.name() + "\" is not selectable.");
            return;
        }
        if (f.kind() != FieldKind.MEASURE) {
            v.add(ErrorCode.KIND_MISMATCH, Ptr.key(ptr, "measure"),
                  "\"" + f.name() + "\" is a dimension; use a dimension projection.");
            return;
        }
        if (m.agg() != null && !f.allowsAgg(m.agg())) {
            v.add(ErrorCode.AGG_NOT_ALLOWED, Ptr.key(ptr, "agg"),
                  "Aggregation \"" + m.agg().wire() + "\" is not allowed on measure \"" + f.name()
                  + "\". Allowed: " + wireAggs(f) + ".");
        }
        // 全量合计要把【各组已经聚合过的结果】再合一次，而 avg / countDistinct 合不了。
        //
        // 这【不是】引擎能力问题（引擎的窗口函数好好的），所以不复用
        // CAPABILITY_NOT_SUPPORTED —— 那个码会让调用方去换个引擎试，
        // 而换哪个引擎都一样。判据与预聚合选表共用 Agg.rollupAgg()。
        if (m.scope() == Scope.ALL) {
            Agg eff = Measures.aggOf(m, model);
            if (eff != null && !eff.rollsUp()) {
                v.add(ErrorCode.SCOPE_ALL_AGG_NOT_COMPOSABLE, Ptr.key(ptr, "scope"),
                      "scope=all computes a grand total by combining the per-group results, "
                      + "and \"" + eff.wire() + "\" cannot be combined that way: the average of "
                      + "per-group averages is not the overall average, and summing per-group "
                      + "distinct counts is not the overall distinct count. "
                      + "sum, min, max and count can.");
            }
        }
        // filtered measure 的内层条件同样受字段能力约束
        if (m.where() != null) checkPredicate(m.where(), model, Ptr.key(ptr, "where"), v);
    }

    // ------------------------------------------------------------ 求值层级

    /**
     * 落在聚合之后的条件，只能引用度量和分组键。
     *
     * <p>这条规则此前不存在：校验期放行，执行期由引擎抛
     * {@code Unknown column 'city' in 'having clause'}。而这个仓库的立场是
     * 「让引擎在运行时抛，远不如在校验期告诉调用方」—— 引擎那句话既不指向
     * 请求里的位置，也说不清该怎么改。
     *
     * <p>这类查询的<b>语义本身就是病的</b>：「gmv 总和，条件是（这一行的 city 是北京
     * 或 总和 >= 500）」—— OR 的两侧在不同的聚合层级上，没法一致求值。
     */
    private void checkAggregationLevels(Query q, ModelSpec model, Violations v) {
        Set<String> groupingKeys = Clustering.groupingKeys(q.select());
        conjuncts(q.where(), model, groupingKeys, Ptr.key(Ptr.ROOT, "where"), v);
    }

    /**
     * 顶层 AND 会被拆开，两半各落各的层；其余结构整体落一边。
     *
     * <p>与 SqlBuilder 拆 WHERE / HAVING 的走法必须一致 —— 走法不一致，
     * 校验器放行的查询就会生成一段引擎不认的 SQL，或者反过来。
     */
    private void conjuncts(Predicate p, ModelSpec model, Set<String> groupingKeys,
                           String ptr, Violations v) {
        if (p instanceof Predicate.And a) {
            for (int i = 0; i < a.operands().size(); i++) {
                conjuncts(a.operands().get(i), model, groupingKeys,
                          Ptr.idx(Ptr.key(ptr, "operands"), i), v);
            }
            return;
        }
        // 落 WHERE 的部分作用在原始行上，维度想引用谁都行
        if (!Clustering.landsInHaving(p, model)) return;
        groupLevelDimensions(p, model, groupingKeys, ptr, v);
    }

    /** 这棵子树整体在聚合之后求值 —— 里面每个维度叶子都必须是分组键。 */
    private void groupLevelDimensions(Predicate p, ModelSpec model, Set<String> groupingKeys,
                                      String ptr, Violations v) {
        switch (p) {
            case Predicate.And a -> {
                for (int i = 0; i < a.operands().size(); i++) {
                    groupLevelDimensions(a.operands().get(i), model, groupingKeys,
                                         Ptr.idx(Ptr.key(ptr, "operands"), i), v);
                }
            }
            case Predicate.Or o -> {
                for (int i = 0; i < o.operands().size(); i++) {
                    groupLevelDimensions(o.operands().get(i), model, groupingKeys,
                                         Ptr.idx(Ptr.key(ptr, "operands"), i), v);
                }
            }
            case Predicate.Not n ->
                    groupLevelDimensions(n.operand(), model, groupingKeys,
                                         Ptr.key(ptr, "operand"), v);
            case Predicate.Leaf leaf -> {
                FieldSpec f = model.field(leaf.field()).orElse(null);
                // 字段不存在 / 是度量：前者已由 checkPredicate 报过，后者本就合法
                if (f == null || f.kind() != FieldKind.DIMENSION) return;
                if (groupingKeys.contains(leaf.field())) return;
                v.add(ErrorCode.DIMENSION_NOT_IN_GROUP_BY, Ptr.key(ptr, "field"),
                      "Dimension \"" + leaf.field() + "\" is used in a condition that is "
                      + "evaluated after aggregation (the same condition also constrains a "
                      + "measure, and OR/NOT cannot be split across the two levels), but it is "
                      + "not a grouping key. A post-aggregation condition may only reference "
                      + "measures and grouping keys. Either project \"" + leaf.field()
                      + "\" without a granularity so it becomes a grouping key, or restructure "
                      + "the condition so the dimension part is a separate AND branch.");
            }
        }
    }

    // -------------------------------------------------------------- predicate

    private void checkPredicate(Predicate p, ModelSpec model, String ptr, Violations v) {
        switch (p) {
            case Predicate.And a -> {
                for (int i = 0; i < a.operands().size(); i++)
                    checkPredicate(a.operands().get(i), model, Ptr.idx(Ptr.key(ptr, "operands"), i), v);
            }
            case Predicate.Or o -> {
                for (int i = 0; i < o.operands().size(); i++)
                    checkPredicate(o.operands().get(i), model, Ptr.idx(Ptr.key(ptr, "operands"), i), v);
            }
            case Predicate.Not n -> checkPredicate(n.operand(), model, Ptr.key(ptr, "operand"), v);
            case Predicate.Leaf leaf -> checkLeaf(leaf, model, ptr, v);
        }
    }

    private void checkLeaf(Predicate.Leaf leaf, ModelSpec model, String ptr, Violations v) {
        Optional<FieldSpec> fo = model.field(leaf.field());
        if (fo.isEmpty()) {
            v.add(ErrorCode.FIELD_NOT_FOUND, Ptr.key(ptr, "field"),
                  "Field \"" + leaf.field() + "\" is not defined in model \"" + model.name() + "\".");
            return;
        }
        FieldSpec f = fo.get();
        if (!f.filterable()) {
            v.add(ErrorCode.FIELD_NOT_FILTERABLE, Ptr.key(ptr, "field"),
                  "Field \"" + f.name() + "\" is not filterable.");
            return;
        }

        // 扩展运算符先走自己的检查链，命中即返回，避免同一处报出多条重叠的错。
        if (leaf instanceof Predicate.Extension ext) {
            if (isReserved(ext.op())) {
                v.add(ErrorCode.RESERVED_OP_NAME, Ptr.key(ptr, "type"),
                      "Operator \"" + ext.op() + "\" is reserved: neutralizing operators are not part of this protocol.");
                return;
            }
            Optional<OperatorSpec> so = model.operator(ext.op());
            if (so.isEmpty()) {
                v.add(ErrorCode.EXTENSION_OP_UNDECLARED, Ptr.key(ptr, "type"),
                      "Extension operator \"" + ext.op() + "\" is not declared by model \"" + model.name() + "\".");
                return;
            }
            if (!f.allowsOp(ext.op())) {
                v.add(ErrorCode.OP_NOT_ALLOWED_ON_FIELD, Ptr.key(ptr, "type"),
                      opDenied(ext.op(), f));
                return;
            }
            OperatorSpec spec = so.get();
            if (spec.arity() != ext.args().size()) {
                v.add(ErrorCode.EXTENSION_ARITY_MISMATCH, Ptr.key(ptr, "args"),
                      "Operator \"" + ext.op() + "\" expects " + spec.arity()
                      + " argument(s), got " + ext.args().size() + ".");
                return;
            }
            for (int i = 0; i < ext.args().size(); i++) {
                ValueType want = i < spec.valueTypes().size() ? spec.valueTypes().get(i) : null;
                Literal got = ext.args().get(i);
                String argPtr = Ptr.idx(Ptr.key(ptr, "args"), i);
                checkRelativeTz(got, argPtr, v);
                if (want != null && !compatible(want, got.type())) {
                    v.add(ErrorCode.VALUE_TYPE_MISMATCH, argPtr,
                          "Argument " + i + " of \"" + ext.op() + "\" expects " + want.wire()
                          + ", got " + got.type().wire() + ".");
                }
            }
            return;
        }

        // 默认拒绝：未在 allowedOps 白名单中出现的运算符一律不允许。
        if (!f.allowsOp(leaf.opName())) {
            v.add(ErrorCode.OP_NOT_ALLOWED_ON_FIELD, Ptr.key(ptr, "type"), opDenied(leaf.opName(), f));
        }

        switch (leaf) {
            case Predicate.Comparison c -> {
                checkRelativeTz(c.value(), Ptr.key(ptr, "value"), v);
                if (!compatible(f.type(), c.value().type())) {
                    v.add(ErrorCode.VALUE_TYPE_MISMATCH, Ptr.key(ptr, "value"),
                          "Field \"" + f.name() + "\" is " + f.type().wire()
                          + ", but the literal is " + c.value().type().wire() + ".");
                }
            }
            case Predicate.InList in -> {
                if (in.values().isEmpty()) {
                    v.add(ErrorCode.IN_LIST_EMPTY, Ptr.key(ptr, "values"),
                          "\"" + in.opName() + "\" requires at least one value.");
                }
                for (int i = 0; i < in.values().size(); i++) {
                    Literal l = in.values().get(i);
                    String lp = Ptr.idx(Ptr.key(ptr, "values"), i);
                    checkRelativeTz(l, lp, v);
                    if (!compatible(f.type(), l.type())) {
                        v.add(ErrorCode.VALUE_TYPE_MISMATCH, lp,
                              "Field \"" + f.name() + "\" is " + f.type().wire()
                              + ", but the literal is " + l.type().wire() + ".");
                    }
                }
            }
            case Predicate.Between b -> {
                boolean loU = b.lower() instanceof Bound.Unbounded;
                boolean upU = b.upper() instanceof Bound.Unbounded;
                if (loU && upU) {
                    v.add(ErrorCode.BETWEEN_BOTH_UNBOUNDED, ptr,
                          "Both bounds are unbounded; that is not a condition — omit the predicate instead.");
                }
                checkBound(b.lower(), f, Ptr.key(ptr, "lower"), v);
                checkBound(b.upper(), f, Ptr.key(ptr, "upper"), v);
            }
            case Predicate.TextMatch t -> {
                if (t.op() == TextOp.LIKE && isBlank(t.escape())) {
                    v.add(ErrorCode.LIKE_ESCAPE_REQUIRED, Ptr.key(ptr, "escape"),
                          "\"like\" requires an explicit escape character.");
                }
                if (f.type() != ValueType.STRING) {
                    v.add(ErrorCode.VALUE_TYPE_MISMATCH, Ptr.key(ptr, "pattern"),
                          "Text matching requires a string field; \"" + f.name() + "\" is " + f.type().wire() + ".");
                }
            }
            case Predicate.NullCheck ignored -> { /* 无值可校验 */ }
            case Predicate.Extension ignored -> { /* 上面已处理 */ }
        }
    }

    private void checkBound(Bound b, FieldSpec f, String ptr, Violations v) {
        if (b instanceof Bound.Value bv) {
            checkRelativeTz(bv.literal(), ptr, v);
            if (!compatible(f.type(), bv.literal().type())) {
                v.add(ErrorCode.VALUE_TYPE_MISMATCH, ptr,
                      "Field \"" + f.name() + "\" is " + f.type().wire()
                      + ", but the bound literal is " + bv.literal().type().wire() + ".");
            }
        }
    }

    /** 相对时间必须带时区 —— 跨时区的「昨天」是不同的一天。 */
    private void checkRelativeTz(Literal l, String ptr, Violations v) {
        if (l instanceof Literal.Relative r && isBlank(r.tz())) {
            v.add(ErrorCode.RELATIVE_TZ_REQUIRED, Ptr.key(ptr, "tz"),
                  "Relative time literals must declare an IANA timezone.");
        }
    }

    // ---------------------------------------------------------------- orderBy

    private void checkOrderBy(Query q, Set<String> aliases, Violations v) {
        String base = Ptr.key(Ptr.ROOT, "orderBy");
        for (int i = 0; i < q.orderBy().size(); i++) {
            OrderBy o = q.orderBy().get(i);
            if (!aliases.contains(o.ref())) {
                v.add(ErrorCode.ORDER_BY_REF_UNKNOWN, Ptr.key(Ptr.idx(base, i), "ref"),
                      "orderBy.ref \"" + o.ref() + "\" does not match any select alias. "
                      + "Project the column first if you want to sort by it.");
            }
        }
    }

    // ----------------------------------------------------------------- limits

    /** 有效值 = min(request, model.limits)。请求只能收窄，不能放宽。 */
    private void checkLimits(Query q, ModelSpec model, Violations v) {
        Limits lim = model.limits();

        if (lim.maxSize() > 0 && q.page().limit() > lim.maxSize()) {
            v.add(ErrorCode.LIMIT_EXCEEDS_MAX, Ptr.key(Ptr.key(Ptr.ROOT, "page"), "limit"),
                  "page.limit " + q.page().limit() + " exceeds the model maximum of " + lim.maxSize() + ".");
        }
        String ob = Ptr.key(Ptr.ROOT, "options");
        if (lim.timeoutMs() > 0 && q.options().timeoutMs() > lim.timeoutMs()) {
            v.add(ErrorCode.OPTIONS_EXCEED_CEILING, Ptr.key(ob, "timeoutMs"),
                  "options.timeoutMs " + q.options().timeoutMs() + " exceeds the ceiling of " + lim.timeoutMs()
                  + ". Options may only narrow limits, never widen them.");
        }
        if (lim.maxBytesScanned() > 0 && q.options().maxBytesScanned() > lim.maxBytesScanned()) {
            v.add(ErrorCode.OPTIONS_EXCEED_CEILING, Ptr.key(ob, "maxBytesScanned"),
                  "options.maxBytesScanned exceeds the ceiling of " + lim.maxBytesScanned() + ".");
        }
    }

    // ----------------------------------------------------------------- helper

    /**
     * 字面量类型与字段类型是否相容。
     * 仅允许 int -> decimal 的安全放宽，绝不反向。
     */
    static boolean compatible(ValueType fieldType, ValueType literalType) {
        if (literalType == ValueType.NULL) return true;
        if (literalType == ValueType.RELATIVE)
            return fieldType == ValueType.DATE || fieldType == ValueType.TIMESTAMP;
        if (fieldType == literalType) return true;
        return fieldType == ValueType.DECIMAL && literalType == ValueType.INT;
    }

    private static boolean isReserved(String op) {
        int i = op.lastIndexOf(':');
        String tail = (i >= 0 ? op.substring(i + 1) : op).toLowerCase(Locale.ROOT);
        return RESERVED_OP_SUFFIXES.contains(tail);
    }

    private static String opDenied(String op, FieldSpec f) {
        return "Operator \"" + op + "\" is not allowed on field \"" + f.name() + "\". Allowed: "
               + (f.allowedOps().isEmpty() ? "(none)" : new TreeSet<>(f.allowedOps())) + ".";
    }

    private static List<String> wireAggs(FieldSpec f) {
        List<String> out = new ArrayList<>();
        for (Agg a : f.allowedAggs()) out.add(a.wire());
        Collections.sort(out);
        return out;
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }
}
