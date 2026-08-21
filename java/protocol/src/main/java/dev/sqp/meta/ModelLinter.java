package dev.sqp.meta;

import dev.sqp.model.Agg;
import dev.sqp.model.FieldKind;
import dev.sqp.model.ValueType;
import dev.sqp.validate.*;

import java.util.*;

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

        lintFields(model, v);
        lintOperators(model, v);
        lintPartitions(model, v);
        lintEngine(model, v, warnings);

        return new Result(v.list(), warnings);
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
