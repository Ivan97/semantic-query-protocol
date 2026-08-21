"""语义模型元数据。

这份声明同时是三样东西：安全边界、UI 契约、治理载体。
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field as dc_field
from pathlib import Path

from enum import Enum

from .ast import Agg, Cluster, FieldKind, ValueType


class Capability(str, Enum):
    """协议定义的引擎能力。

    一项能力只有在同时满足两个条件时才存在：某个查询特性映射到它，
    且现实中有引擎缺少它。不满足就不该进这个枚举 —— 能力清单膨胀的代价
    是每个引擎画像都要多填一行。
    """

    NULLS_ORDERING = "nullsOrdering"                # orderBy[i].nulls
    CASE_INSENSITIVE_MATCH = "caseInsensitiveMatch"  # TextMatch.ignoreCase
    FILTERED_MEASURE = "filteredMeasure"             # MeasureProjection.where
    COMPARE_PERIOD = "comparePeriod"                 # MeasureProjection.compare
    SCOPE_ALL = "scopeAll"                           # scope = all，需窗口函数
    TIME_FILL = "timeFill"                           # DimensionProjection.fill
    OR_PREDICATE = "orPredicate"
    NOT_PREDICATE = "notPredicate"
    CURSOR_PAGINATION = "cursorPagination"


class CapabilitySupport(str, Enum):
    """引擎对某项能力的支持程度。三态，**没有第四种「静默降级」**。

    引擎自作主张地把不支持的语义换成一个近似实现，是最难查的一类 bug：
    结果悄悄不对，没人会来报障。
    """

    UNSUPPORTED = "unsupported"  #: 未声明即视为不支持 —— 默认拒绝
    NATIVE = "native"            #: 原生支持，直接下推
    EMULATED = "emulated"        #: 能模拟且语义等价，放行但必须发 warning


@dataclass(frozen=True, slots=True)
class HintSpec:
    """执行提示的声明。

    **绝不做自由 KV 透传。**代价是三条：调用方代码绑死引擎（而「换引擎不动
    调用方」正是语义层存在的理由）；无法校验、无法审计；以及它是个注入面 ——
    有些引擎的 session property 能改语义、能读文件。

    名字必须是**协议中立的语义名**（``splitSize``），不是引擎原生名
    （``odps.sql.mapper.split.size``）。映射写在 Dialect 里。
    """

    name: str
    type: str = "int"           # "int" | "bool" | "string"
    min: int | None = None
    max: int | None = None
    values: tuple[str, ...] = ()
    unit: str | None = None
    description: str | None = None

    def type_matches(self, v) -> bool:
        return self.type == v.type


@dataclass(frozen=True, slots=True)
class EngineSpec:
    """引擎画像。

    能力属于**引擎**而非模型：同一份画像应当被所有跑在该引擎上的模型共享。
    这样「默认拒绝」的成本就只是「每个引擎写一次」。
    """

    family: str
    capabilities: dict = dc_field(default_factory=dict)
    #: 允许调用方传入的执行提示。未声明的一律拒绝 —— 默认拒绝。
    hints: tuple = ()

    def hint(self, name: str):
        """未声明即拒绝 —— 与能力检查同一条默认。"""
        for h in self.hints:
            if h.name == name:
                return h
        return None

    def support(self, cap: Capability) -> CapabilitySupport:
        """未声明即不支持。"""
        return self.capabilities.get(cap, CapabilitySupport.UNSUPPORTED)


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
class PartitionKey:
    """分区键：语义层字段到物理分区列的映射。

    语义层与物理层的类型可以不同 —— MaxCompute 的 ``ds`` 通常是 ``yyyymmdd``
    字符串，但语义层仍应声明 ``order_time: date``，调用方永远传标准日期，
    格式转换在 Dialect 里做。**物理细节泄漏进语义层，等于把方言差异推给了
    每个调用方。**
    """

    field: str
    column: str = ""
    format: str | None = None
    required: bool = False


@dataclass(frozen=True, slots=True)
class PhysicalBinding:
    """物理绑定。**纯服务端配置，不出现在对外的模型元数据中** ——
    客户端不该知道底下是哪张表、哪个分区列。与 ``row_filter`` 同级。"""

    table: str | None = None
    partition_keys: tuple[PartitionKey, ...] = ()

    def required_keys(self) -> list[PartitionKey]:
        return [k for k in self.partition_keys if k.required]


class WeekStart(str, Enum):
    """周起始日。影响 ``granularity = week`` 的截断。

    模型级声明，不是请求级 —— 同一张报表的「周」定义不能随请求变，
    否则同一个看板里两个组件会给出不同的周聚合，而且没人会发现。
    """

    MONDAY = "monday"   #: ISO-8601 默认
    SUNDAY = "sunday"


@dataclass(frozen=True, slots=True)
class ModelSpec:
    name: str
    display_name: str | None = None
    fields: tuple[FieldSpec, ...] = ()
    operators: tuple[OperatorSpec, ...] = ()
    limits: Limits = dc_field(default_factory=Limits)
    # 引擎画像。缺省时不做能力检查（存量模型不受影响）；
    # 一旦声明，未列出的能力即视为不支持。
    engine: EngineSpec | None = None
    #: 周起始日，影响 granularity = week 的截断。见 docs/semantics.md §1.6。
    week_start: WeekStart = WeekStart.MONDAY
    #: 物理绑定。纯服务端配置，不对外暴露。
    physical: PhysicalBinding | None = None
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


def load_engines(directory: str | Path) -> dict[str, EngineSpec]:
    """加载引擎画像目录。

    画像属于**引擎**而非模型 —— 一份画像被所有跑在该引擎上的模型共享。
    这正是「未声明的能力默认拒绝」划得来的原因：成本只是「每个引擎写一次」。
    """
    out: dict[str, EngineSpec] = {}
    for f in sorted(Path(directory).glob("*.json")):
        with open(f, encoding="utf-8") as fh:
            spec = _engine_from_dict(json.load(fh))
        if spec is not None:
            out[spec.family] = spec
    return out


def load_model(path: str | Path, engines: dict[str, EngineSpec] | None = None) -> ModelSpec:
    """从 JSON 文件读取模型定义。

    与查询读取器不同，这里是宽松的：模型定义是服务端配置，由运维掌控，
    不是不可信输入。严格模式的价值在于挡住调用方的笔误，
    对自家配置文件用同一套标准只会徒增摩擦。
    """
    with open(path, encoding="utf-8") as fh:
        return model_from_dict(json.load(fh), engines)


def _engine_from_dict(e: dict) -> EngineSpec | None:
    """解析一份引擎画像。inline 与独立文件共用这段。"""
    if not isinstance(e, dict):
        return None
    caps = {}
    for k, val in (e.get("capabilities") or {}).items():
        if k in Capability._value2member_map_ and val in CapabilitySupport._value2member_map_:
            caps[Capability(k)] = CapabilitySupport(val)
    hs = tuple(
        HintSpec(name=h.get("name", ""), type=h.get("type", "int"),
                 min=h.get("min"), max=h.get("max"),
                 values=tuple(h.get("values", [])),
                 unit=h.get("unit"), description=h.get("description"))
        for h in (e.get("hints") or []))
    return EngineSpec(family=e.get("family", ""), capabilities=caps, hints=hs)


def model_from_dict(d: dict, engines: dict[str, EngineSpec] | None = None) -> ModelSpec:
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

    physical = None
    ph = d.get("physical")
    if isinstance(ph, dict):
        physical = PhysicalBinding(
            table=ph.get("table"),
            partition_keys=tuple(
                PartitionKey(field=k.get("field", ""), column=k.get("column", ""),
                             format=k.get("format"), required=bool(k.get("required", False)))
                for k in ph.get("partitionKeys", [])),
        )

    engine = None
    e = d.get("engine")
    if isinstance(e, str):
        # 按名引用共享画像。引用不存在的画像必须**启动即失败** ——
        # 静默置空会让能力检查悄悄关掉，那正是这套设计要消灭的失败模式。
        if not engines or e not in engines:
            raise ValueError(
                f'Model "{d.get("name")}" references engine profile "{e}", '
                f"but it was not found in {sorted(engines or [])}.")
        engine = engines[e]
    elif isinstance(e, dict):
        engine = _engine_from_dict(e)

    return ModelSpec(
        name=d.get("name", ""),
        display_name=d.get("displayName"),
        fields=tuple(fields),
        operators=operators,
        limits=limits,
        engine=engine,
        week_start=(WeekStart(d["weekStart"])
                    if d.get("weekStart") in WeekStart._value2member_map_
                    else WeekStart.MONDAY),
        physical=physical,
    )
