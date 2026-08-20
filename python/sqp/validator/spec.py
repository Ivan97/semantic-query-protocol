"""语义模型元数据。

这份声明同时是三样东西：安全边界、UI 契约、治理载体。
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field as dc_field
from pathlib import Path

from .ast import Agg, Cluster, FieldKind, ValueType


@dataclass(frozen=True, slots=True)
class FieldSpec:
    """字段能力声明。

    **默认拒绝**：``allowed_ops`` 为空即表示该字段不可用于任何过滤条件。

    对照：某些实现的字段级白名单默认为空集合、含义却是「全部允许」，
    于是新加一个字段自动获得全部查询能力，包括模糊匹配。
    机制是对的，默认值反了。此处取其机制，反其默认。
    """

    name: str
    kind: FieldKind
    type: ValueType
    display_name: str | None = None
    unit: str | None = None
    selectable: bool = False
    filterable: bool = False
    groupable: bool = False
    temporal: bool = False
    allowed_ops: frozenset[str] = frozenset()
    allowed_aggs: frozenset[Agg] = frozenset()
    default_agg: Agg | None = None
    cluster: Cluster = Cluster.AUTO

    def allows_op(self, op_name: str) -> bool:
        """默认拒绝：未在白名单中出现的运算符一律不允许。"""
        return op_name in self.allowed_ops

    def allows_agg(self, agg: Agg) -> bool:
        return agg in self.allowed_aggs

    def is_clustered(self, group_by_fields: list[str]) -> bool:
        """条件应落 WHERE 还是 HAVING —— 由字段性质推导，不由调用方标记。

        让调用方标记就必然出现「标记与实际不符」的冲突，
        而冲突时以谁为准是讲不清楚的。推导则天然无冲突。
        """
        if self.cluster is Cluster.TRUE:
            return True
        if self.cluster is Cluster.FALSE:
            return False
        return self.kind is FieldKind.MEASURE or self.name not in group_by_fields


@dataclass(frozen=True, slots=True)
class OperatorSpec:
    """扩展运算符声明。不声明元数与值类型，校验器和前端就无法处理它。"""

    name: str
    arity: int = 0
    value_types: tuple[ValueType, ...] = ()
    description: str | None = None


@dataclass(frozen=True, slots=True)
class Limits:
    """资源上限。声明在被治理的对象上，比散落在每次请求里更难绕过。0 表示不限制。"""

    max_size: int = 0
    max_offset: int = 0
    timeout_ms: int = 0
    max_bytes_scanned: int = 0


@dataclass(frozen=True, slots=True)
class ModelSpec:
    name: str
    display_name: str | None = None
    fields: tuple[FieldSpec, ...] = ()
    operators: tuple[OperatorSpec, ...] = ()
    limits: Limits = dc_field(default_factory=Limits)
    # 行级安全谓词。服务端始终把它与用户谓词树做 AND。
    # 仅存在于服务端配置，不出现在对外的模型元数据响应中。
    row_filter: object | None = None

    def field(self, name: str) -> FieldSpec | None:
        for f in self.fields:
            if f.name == name:
                return f
        return None

    def operator(self, name: str) -> OperatorSpec | None:
        for o in self.operators:
            if o.name == name:
                return o
        return None


class ModelRegistry:
    __slots__ = ("_models",)

    def __init__(self) -> None:
        self._models: dict[str, ModelSpec] = {}

    def register(self, spec: ModelSpec) -> "ModelRegistry":
        self._models[spec.name] = spec
        return self

    def get(self, name: str) -> ModelSpec | None:
        return self._models.get(name)

    def all(self) -> list[ModelSpec]:
        return list(self._models.values())


# ----------------------------------------------------------------- 读取（宽松）


def load_model(path: str | Path) -> ModelSpec:
    """从 JSON 文件读取模型定义。

    与查询读取器不同，这里是宽松的：模型定义是服务端配置，由运维掌控，
    不是不可信输入。严格模式的价值在于挡住调用方的笔误，
    对自家配置文件用同一套标准只会徒增摩擦。
    """
    with open(path, encoding="utf-8") as fh:
        return model_from_dict(json.load(fh))


def model_from_dict(d: dict) -> ModelSpec:
    fields = []
    for f in d.get("fields", []):
        aggs = frozenset(Agg(a) for a in f.get("allowedAggs", []) if a in Agg._value2member_map_)
        fields.append(
            FieldSpec(
                name=f["name"],
                kind=FieldKind(f.get("kind", "dimension")),
                type=ValueType(f.get("type", "string")),
                display_name=f.get("displayName"),
                unit=f.get("unit"),
                selectable=bool(f.get("selectable", False)),
                filterable=bool(f.get("filterable", False)),
                groupable=bool(f.get("groupable", False)),
                temporal=bool(f.get("temporal", False)),
                allowed_ops=frozenset(f.get("allowedOps", [])),
                allowed_aggs=aggs,
                default_agg=Agg(f["defaultAgg"]) if f.get("defaultAgg") else None,
                cluster=Cluster(f.get("cluster", "auto")),
            )
        )

    operators = tuple(
        OperatorSpec(
            name=o["name"],
            arity=int(o.get("arity", 0)),
            value_types=tuple(ValueType(v) for v in o.get("valueTypes", [])),
            description=o.get("description"),
        )
        for o in d.get("operators", [])
    )

    lim = d.get("limits", {})
    limits = Limits(
        max_size=int(lim.get("maxSize", 0)),
        max_offset=int(lim.get("maxOffset", 0)),
        timeout_ms=int(lim.get("timeoutMs", 0)),
        max_bytes_scanned=int(lim.get("maxBytesScanned", 0)),
    )

    return ModelSpec(
        name=d.get("name", ""),
        display_name=d.get("displayName"),
        fields=tuple(fields),
        operators=operators,
        limits=limits,
    )
