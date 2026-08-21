"""模型定义 lint。

JSON Schema 管形状，lint 管**语义**：那些形状合法、但配出来根本没法用的模型。

最典型的是分区键指向了一个 ``filterable: false`` 的字段 —— schema 挑不出毛病，
但这个模型的**每一次查询都会被拒绝**：分区约束要求带过滤条件，字段能力却禁止
对它过滤。这类错误在加载期一秒就能发现，留到线上就是「这个模型怎么查都报错」。
"""

from __future__ import annotations

from .ast import FieldKind, ValueType
from .errors import ErrorCode, ValidationWarning, Violation, Violations, WarningCode
from .spec import Capability, ModelSpec

#: 能裁剪分区的运算符。与 core.PRUNING_OPS 保持一致。
_PRUNING_OPS = frozenset({"eq", "in", "between", "gt", "gte", "lt", "lte"})

_TEMPORAL_TYPES = {ValueType.DATE, ValueType.TIMESTAMP}

#: 保留参数名，hint 不得与之冲突（紧凑绑定里它们是保留字）。
_RESERVED_NAMES = frozenset({
    "select", "orderBy", "limit", "cursor", "tenant", "actor", "purpose",
    "waitMs", "timeoutMs", "maxBytesScanned", "echo",
})


class ModelLintResult:
    __slots__ = ("violations", "warnings")

    def __init__(self, violations, warnings):
        self.violations = tuple(violations)
        self.warnings = tuple(warnings)

    @property
    def ok(self) -> bool:
        return not self.violations

    @property
    def keys(self) -> list[str]:
        return sorted(v.key() for v in self.violations)

    @property
    def warning_keys(self) -> list[str]:
        return sorted(w.key() for w in self.warnings)


def lint(model: ModelSpec) -> ModelLintResult:
    """检查模型定义本身。target 用模型内路径，不是查询的 JSON Pointer。"""
    v = Violations()
    warnings: list[ValidationWarning] = []

    _fields(model, v)
    _operators(model, v)
    _partitions(model, v)
    _engine(model, v, warnings)

    return ModelLintResult(v.items, warnings)


def _fields(model: ModelSpec, v: Violations) -> None:
    seen: set[str] = set()
    declared_ops = {o.name for o in model.operators}

    for i, f in enumerate(model.fields):
        p = f"/fields/{i}"

        if f.name in seen:
            v.add(ErrorCode.MODEL_DUPLICATE_FIELD, f"{p}/name",
                  f'Duplicate field name "{f.name}".')
        seen.add(f.name)

        if f.kind is FieldKind.DIMENSION:
            if f.allowed_aggs:
                v.add(ErrorCode.MODEL_AGG_ON_DIMENSION, f"{p}/allowedAggs",
                      f'"{f.name}" is a dimension; aggregations do not apply.')
            if f.default_agg is not None:
                v.add(ErrorCode.MODEL_AGG_ON_DIMENSION, f"{p}/defaultAgg",
                      f'"{f.name}" is a dimension; defaultAgg does not apply.')
        else:
            if f.groupable:
                v.add(ErrorCode.MODEL_GROUPABLE_MEASURE, f"{p}/groupable",
                      f'"{f.name}" is a measure; it cannot be a grouping key.')
            if f.selectable and not f.allowed_aggs:
                v.add(ErrorCode.MODEL_MEASURE_NOT_AGGREGATABLE, f"{p}/allowedAggs",
                      f'Measure "{f.name}" is selectable but declares no allowed aggregation, '
                      "so it can never be projected.")
            if f.default_agg is not None and f.default_agg not in f.allowed_aggs:
                v.add(ErrorCode.MODEL_DEFAULT_AGG_NOT_ALLOWED, f"{p}/defaultAgg",
                      f'defaultAgg "{f.default_agg.value}" is not in allowedAggs '
                      f'{sorted(a.value for a in f.allowed_aggs)}.')

        if f.temporal and f.type not in _TEMPORAL_TYPES:
            v.add(ErrorCode.MODEL_TEMPORAL_TYPE_MISMATCH, f"{p}/temporal",
                  f'"{f.name}" is marked temporal but its type is {f.type.value}.')

        for op in sorted(f.allowed_ops):
            if op.startswith("x:") and op not in declared_ops:
                v.add(ErrorCode.MODEL_UNDECLARED_EXTENSION_OP, f"{p}/allowedOps",
                      f'Field "{f.name}" allows extension operator "{op}", '
                      "but the model does not declare it.")


def _operators(model: ModelSpec, v: Violations) -> None:
    for i, o in enumerate(model.operators):
        if o.value_types and len(o.value_types) != o.arity:
            v.add(ErrorCode.MODEL_OPERATOR_ARITY_MISMATCH, f"/operators/{i}/valueTypes",
                  f'Operator "{o.name}" declares arity {o.arity} '
                  f"but lists {len(o.value_types)} value type(s).")


def _partitions(model: ModelSpec, v: Violations) -> None:
    if model.physical is None:
        return
    by_name = {f.name: f for f in model.fields}
    for i, pk in enumerate(model.physical.partition_keys):
        p = f"/physical/partitionKeys/{i}"
        spec = by_name.get(pk.field)
        if spec is None:
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNKNOWN, f"{p}/field",
                  f'Partition key references unknown field "{pk.field}".')
            continue
        if not pk.required:
            continue
        # 关键检查：必需分区键必须真的能被过滤，否则这个模型查不了
        if not spec.filterable:
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, f"{p}/field",
                  f'Partition key "{pk.field}" is required but the field is not filterable — '
                  "every query against this model would be rejected.")
        elif not (spec.allowed_ops & _PRUNING_OPS):
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, f"{p}/field",
                  f'Partition key "{pk.field}" is required but none of its allowedOps '
                  f"{sorted(spec.allowed_ops)} can prune a partition "
                  f"(need one of {sorted(_PRUNING_OPS)}).")


def _engine(model: ModelSpec, v: Violations, warnings: list) -> None:
    if model.engine is None:
        return

    missing = [c.value for c in Capability if c not in model.engine.capabilities]
    if missing:
        warnings.append(ValidationWarning(
            WarningCode.MODEL_CAPABILITY_INCOMPLETE, "/engine/capabilities",
            f'Engine "{model.engine.family}" does not declare {sorted(missing)}; '
            "they default to unsupported."))

    for i, h in enumerate(model.engine.hints):
        p = f"/engine/hints/{i}"
        if h.name in _RESERVED_NAMES:
            v.add(ErrorCode.MODEL_HINT_NAME_RESERVED, f"{p}/name",
                  f'Hint name "{h.name}" collides with a reserved parameter name.')
        if h.type != "int" and (h.min is not None or h.max is not None):
            v.add(ErrorCode.MODEL_HINT_RANGE_ON_NON_INT, f"{p}/type",
                  f'Hint "{h.name}" declares min/max but its type is {h.type}.')
        if h.type != "string" and h.values:
            v.add(ErrorCode.MODEL_HINT_VALUES_ON_NON_STRING, f"{p}/type",
                  f'Hint "{h.name}" declares values but its type is {h.type}.')
        if h.min is not None and h.max is not None and h.min > h.max:
            v.add(ErrorCode.MODEL_HINT_RANGE_INVERTED, f"{p}/min",
                  f'Hint "{h.name}" has min {h.min} greater than max {h.max}.')
