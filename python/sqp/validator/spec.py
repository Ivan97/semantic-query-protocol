"""语义模型元数据。

这份声明同时是三样东西：安全边界、UI 契约、治理载体。
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field as dc_field
from pathlib import Path

from enum import Enum

from .ast import Agg, FieldKind, Fn, Literal, ValueType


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
    #: 本引擎对中性函数的支持度。与能力是**两个不同的轴**，故意不合并：
    #: 能力关的是「这个**查询**能不能被表达」，由调用方触发；
    #: 函数关的是「这个**模型**能不能装载到这个引擎上」，由模型作者触发。
    functions: dict = dc_field(default_factory=dict)
    #: 允许调用方传入的执行提示。未声明的一律拒绝 —— 默认拒绝。
    hints: tuple = ()

    def supports_fn(self, fn: Fn) -> "CapabilitySupport":
        """未声明即不支持 —— 与能力检查同一条默认。

        对函数，``emulated`` 要有人举证。能力那侧等价有明确标准（``ISNULL`` 前导键
        模拟 NULLS LAST，结果逐字节相同）；而用字符串操作近似一个 JSON 抽取**不是**
        等价，那正是「引擎自作主张换近似实现」这种最难查的 bug。
        """
        return self.functions.get(fn, CapabilitySupport.UNSUPPORTED)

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
class ExprFieldRef:
    """对模型中另一个字段的引用。

    必须指向一个**非计算**字段 —— 计算字段引用计算字段就会有环，而「默认拒绝」
    这条规矩在这里的落法是：不允许，于是环不可能存在。嵌套用嵌套的调用表达，
    表达力没有损失。
    """

    field: str


@dataclass(frozen=True, slots=True)
class ExprConst:
    """模型里的常量（JSON 路径、分隔符、下标、兜底值）。

    沿用协议的带类型字面量，不另造一套形状。
    """

    value: Literal


@dataclass(frozen=True, slots=True)
class ExprColumn:
    """直接指向一个物理列 —— 给同一列换一个语义身份。

    存在的理由是一个真实的表达力缺口：``gmv`` 声明为度量，于是 ``gmv >= 500``
    永远意味着 ``HAVING SUM(gmv) >= 500``，**协议说不出「只统计单笔 >= 500 的订单」**。

    补法不是给谓词加「按行还是按组」的查询期开关 —— 那会让同一个字段有两种含义，
    而 ``allowed_ops`` 只能对着字段名说话，没法「允许按组过滤但禁止按单笔过滤」。
    正确的补法是让**模型**把同一列再暴露一次：``gmv`` 是度量，``order_amount``
    是维度（行级、可过滤、不可分组）。落 WHERE 还是 HAVING 仍由字段性质推导。
    """

    column: str


@dataclass(frozen=True, slots=True)
class ExprCall:
    """中性函数调用。既可以是整个表达式，也可以作为另一个调用的实参（嵌套）。"""

    fn: Fn
    args: tuple = ()


@dataclass(frozen=True, slots=True)
class ExprNative:
    """逐方言原生 SQL 片段，按引擎 family 索引。

    **显式的逃生口**：有些东西确实没有跨引擎形式，硬造一个中性名是「抽象错了，
    将来所有引擎都得围着这个错误的名字适配」。用它把模型明确标成引擎绑定的，
    linter 据此拒绝把该模型装载到别的引擎上 —— 比假装可移植诚实。

    **诚实的说法**：它是一段不透明 SQL，加载期能检查的只有「当前引擎有没有对应的
    绑定」。返回类型对不对、有没有引用不存在的列，一概验不了。这不是实现偷懒，
    是这种形态的固有代价，也正是它应当罕见的理由。
    """

    bindings: dict

    def for_engine(self, family: str) -> str | None:
        return self.bindings.get(family)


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
    #: 非空即**计算字段**：值不来自同名列，而是由表达式算出来。
    #: 这对调用方完全透明 —— 它看到的还是一个普通字段，安全边界与 UI 契约一件不变。
    expr: object | None = None
    #: 这个字段来自哪条关系。None 表示来自主表。
    #:
    #: 属性名带下划线是因为 ``from`` 是 Python 关键字——与 wire 上的 "from"
    #: 对应。这类刻意的绑定差异本仓库还有两处（as/alias、字面量标签）。
    #:
    #: 与 expr 一样是**纯服务端配置**，不出现在 GetModel 的响应里——
    #: 调用方看到的只是一个普通字段，不该知道它来自另一张表。
    from_: str | None = None

    @property
    def is_computed(self) -> bool:
        return self.expr is not None

    def allows_op(self, op_name: str) -> bool:
        """默认拒绝：未在白名单中出现的运算符一律不允许。"""
        return op_name in self.allowed_ops

    def allows_agg(self, agg: Agg) -> bool:
        return agg in self.allowed_aggs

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


class JoinKind(str, Enum):
    """连接类型。**没有默认值** —— 模型作者必须显式选一个。

    因为这两者的差别是**会不会静默丢行**：维表不全时（迟到维度、参照完整性
    缺口，在真实数仓里极其常见）INNER 让事实无声消失。本仓库的 dim_seller
    故意缺一个商家，就是为了让这个差别有东西可测：left 7500 / inner 6000。
    """

    INNER = "inner"
    LEFT = "left"


class Cardinality(str, Enum):
    """关系的基数。**推导出来的，模型里没有这个字段** —— 见 Relation.cardinality。"""

    TO_ONE = "toOne"
    TO_MANY = "toMany"


@dataclass(frozen=True, slots=True)
class JoinColumn:
    """一对连接列。

    用「对」而不是两个平行数组：后者可以长度不等，而那是一个**不该表示得出来
    的状态**。多列 join 时配对关系也一眼可见。

    ``local`` 是**本模型的字段名**，``foreign`` 是**目标表的列名**——
    目标表不是一个模型，它没有字段。
    """

    local: str
    foreign: str


@dataclass(frozen=True, slots=True)
class Relation:
    """一条关系（join）。**纯服务端配置**——调用方看到的只是一个普通字段。

    ``on`` 是字段名对而不是逐方言 SQL 片段：可验证、可移植、可推导。
    expr.bindings 存在的理由是「有些计算没有跨引擎形式」，而 join 条件不属于
    那一类——「A 表这几个字段等于 B 表这几个字段」在三个引擎里是同一件事。
    """

    name: str
    table: str
    alias: str | None = None
    grain: tuple[str, ...] = ()
    on: tuple[JoinColumn, ...] = ()
    kind: JoinKind | None = None

    @property
    def cardinality(self) -> Cardinality:
        """一对一还是一对多 —— **从粒度推导，不由模型声明**。

        判据是连接键是否覆盖目标表的粒度::

            dim_seller  grain={seller_id}    键={seller_id}  ⊇ → toOne
            trade_tag   grain={mobile,tag}   键={mobile}     ⊊ → toMany

        为什么不让模型作者声明：手工声明的基数**写错了没人知道**，
        它会是下一个「声明了没人执行」。从粒度推导则可验证（粒度本身有执行
        用例守着）且不可能漂移（没有第二处声明）。

        目标 grain 没声明时保守地当作 toMany：说不出「一行代表什么」，
        就没有依据断言「最多匹配一行」。
        """
        if not self.grain:
            return Cardinality.TO_MANY
        keys = {c.foreign for c in self.on}
        return Cardinality.TO_ONE if keys >= set(self.grain) else Cardinality.TO_MANY


@dataclass(frozen=True, slots=True)
class RollupMeasure:
    """预聚合表里的一列度量：``field`` 的 ``agg`` 存在 ``column`` 里。

    三段都省不掉。尤其是 ``agg``：同一个字段可以有多列（``gmv_sum`` 与
    ``gmv_max``），而它们能回答的问题完全不同。不写的话，一列 ``gmv`` 到底是
    和还是最大值只能靠列名猜，而猜错了是**静默算错**。
    """

    field: str
    agg: Agg | None
    column: str


@dataclass(frozen=True, slots=True)
class Rollup:
    """一张预聚合表。

    **不是「第二个物理绑定」，是明细表的一个可选加速。** 两者不对等：
    明细表**永远**答得了任何查询，预聚合表只在它答得对的时候才被选中。

    选表规则（以及为什么默认必须是「不选」）见
    ``docs/design/semantic-layer.md``。这个实现只做 **lint**：它没有 SQL
    生成器，选表发生在 Java 侧。跨语言一致性覆盖的是**校验**。

    验不了的那一条写在这里：``grain`` 里的时间字段**必须按基表粒度存**。
    预聚合表按月存而模型说它是天，生成的 SQL 完全合法，
    每个月的数字被贴到该月第一天上 —— 而这里没有那张表的列清单，查不了。
    """

    table: str
    grain: tuple[str, ...] = ()
    measures: tuple[RollupMeasure, ...] = ()


@dataclass(frozen=True, slots=True)
class PhysicalBinding:
    """物理绑定。**纯服务端配置，不出现在对外的模型元数据中** ——
    客户端不该知道底下是哪张表、哪个分区列。与 ``row_filter`` 同级。"""

    table: str | None = None
    partition_keys: tuple[PartitionKey, ...] = ()
    alias: str = "t"
    relations: tuple[Relation, ...] = ()
    rollups: tuple[Rollup, ...] = ()

    def required_keys(self) -> list[PartitionKey]:
        return [k for k in self.partition_keys if k.required]

    @property
    def has_relations(self) -> bool:
        return bool(self.relations)

    def relation(self, name: str) -> Relation | None:
        for r in self.relations:
            if r.name == name:
                return r
        return None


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
    #: 一行代表什么 —— 哪几个字段唯一确定一行。
    #:
    #: 用**字段名**而不是物理列名：它是建模声明不是存储细节，物理表换绑之后
    #: 依然成立，调用方也看得到（countDistinct 里「一个」的定义就是它）。
    #:
    #: 粒度不是注释，是**可执行的断言** —— 执行用例会拿两个引擎真去验证它唯一。
    #: 声明错的粒度比没有粒度更危险：它会让扇出判定与预聚合选择一起错，
    #: 而且错得静默。设计见 docs/design/semantic-layer.md。
    grain: tuple[str, ...] = ()

    @property
    def has_grain(self) -> bool:
        """粒度是否已声明。缺省不是错误——存量模型不受影响，与 engine 同一条原则。"""
        return bool(self.grain)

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
    """模型注册表。

    **这里刻意还是可变的**，与 Java 侧的不可变快照不一样 —— 不是漏改。

    Java 侧改成不可变，是因为它接上了会重载的 ``ModelStore``：一次请求要
    校验一次、取模型执行一次，中间被重载改掉就是「按 A 校验、按 B 执行」。
    这个实现的模型**在启动时从文件加载一次，之后再也不变**，那个缝够不到。

    照着抄一份不可变版本，就得配一条用例；而这里没有任何东西能让它失败 ——
    一条不会失败的用例什么都没证明。

    **什么时候必须改**：这个实现哪天也接上 ``ModelStore``（或者任何能在运行期
    改模型的东西）。那时要跟着做的是两层，缺一不可 ——
    注册表不可变，且一次请求只取一次快照。
    只做第一层不够：每次现取一份不可变快照，两次取到的仍然可以是不同的两份。
    见 ``docs/api.md`` 的「一次请求只看见一个版本的模型」。
    """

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
    # 函数支持度。与能力同一条默认：未声明即不支持。
    # 未知函数名**不能静默丢弃** —— 那会让画像里一个拼错的名字表现为
    # 「这个引擎不支持该函数」，而报错会指向模型，指错地方。
    fns = {}
    for k, val in (e.get("functions") or {}).items():
        if k not in Fn._value2member_map_:
            raise ValueError(
                f'Engine profile "{e.get("family", "")}" declares unknown function "{k}". '
                f"Known: {[f.value for f in Fn]}")
        if val in CapabilitySupport._value2member_map_:
            fns[Fn(k)] = CapabilitySupport(val)
    hs = tuple(
        HintSpec(name=h.get("name", ""), type=h.get("type", "int"),
                 min=h.get("min"), max=h.get("max"),
                 values=tuple(h.get("values", [])),
                 unit=h.get("unit"), description=h.get("description"))
        for h in (e.get("hints") or []))
    return EngineSpec(family=e.get("family", ""), capabilities=caps, functions=fns, hints=hs)


# --------------------------------------------------------------- 计算字段表达式

#: 模型常量允许的类型。date / timestamp / relative 被挡在外面是有意的：
#: 相对时间要在**查询期**按调用方时区求值，写进模型就意味着
#: 「这个字段的含义随查询时刻漂移」，而模型是被治理、被版本化的东西。
_CONST_TYPES = {ValueType.STRING, ValueType.INT, ValueType.DECIMAL, ValueType.BOOL}


def _expr(d, field_name: str):
    """计算字段表达式。

    这一段是读取器里**唯一严格的地方**，与「模型是自家配置，宽松即可」那条并不矛盾：
    宽松的代价在别处只是「配了没生效」，在这里却是**静默换一列** —— 函数名拼错、
    形状写歪，如果按宽松处理返回 None，这个字段就退化成裸列名，查出来是另一列的值，
    而且一路绿着。本仓库为 ``from_wire`` 返回 None 这种形状出过 7 个洞。
    """
    if d is None:
        return None
    where = f'Field "{field_name}" expr'
    if not isinstance(d, dict):
        raise ValueError(f"{where} must be an object.")

    forms = sum(k in d for k in ("fn", "bindings", "column"))
    if forms != 1:
        raise ValueError(
            f'{where} must declare exactly one of "column" (a physical column), '
            f'"fn" (portable function) or "bindings" (engine-bound SQL); got {forms}.')
    has_bindings = "bindings" in d

    if "column" in d:
        col = str(d["column"])
        if not col.strip():
            raise ValueError(f"{where} column must not be blank.")
        return ExprColumn(column=col)

    if has_bindings:
        b = d["bindings"]
        if not isinstance(b, dict) or not b:
            raise ValueError(
                f"{where} bindings must be a non-empty object keyed by engine family.")
        return ExprNative(bindings=dict(b))
    return _call(d, where)


def _call(d: dict, where: str) -> ExprCall:
    name = d.get("fn", "")
    if name not in Fn._value2member_map_:
        raise ValueError(
            f'{where} references unknown function "{name}". The neutral set is closed: '
            f'{[f.value for f in Fn]}. Engine-specific functions go in "bindings".')
    return ExprCall(fn=Fn(name), args=tuple(_arg(a, where) for a in d.get("args", [])))


def _arg(a, where: str):
    if not isinstance(a, dict):
        raise ValueError(f"{where} has a malformed argument.")
    if "fn" in a:
        return _call(a, where)
    if "field" in a:
        return ExprFieldRef(field=str(a["field"]))
    if "const" in a:
        return ExprConst(value=_constant(a["const"], where))
    raise ValueError(
        f'{where} argument must be one of {{"field"}}, {{"const"}} or a nested {{"fn"}}.')


def _constant(c, where: str) -> Literal:
    if not isinstance(c, dict) or "t" not in c or "v" not in c:
        raise ValueError(f'{where} constant must be a typed literal {{"t":..,"v":..}}.')
    if c["t"] not in ValueType._value2member_map_:
        raise ValueError(f'{where} constant has unknown type "{c["t"]}".')
    t = ValueType(c["t"])
    if t not in _CONST_TYPES:
        raise ValueError(
            f'{where} constant type "{t.value}" is not allowed in a model expression; '
            "use string / int / decimal / bool.")
    v = c["v"]
    if t is ValueType.INT:
        v = int(v)
    elif t is ValueType.BOOL:
        v = bool(v)
    else:
        v = str(v)
    return Literal(type=t, value=v)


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
                expr=_expr(f.get("expr"), f["name"]),
                from_=f.get("from"),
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
            alias=ph.get("alias") or "t",
            # kind 没有默认值——读不出来就是 None，lint 会拒。给它默认 left
            # 等于替模型作者做了一个「会不会丢行」的决定
            relations=tuple(
                Relation(
                    name=r.get("name", ""),
                    table=r.get("table", ""),
                    alias=r.get("alias") or r.get("name", ""),
                    grain=tuple(r.get("grain") or ()),
                    on=tuple(JoinColumn(local=c.get("local", ""), foreign=c.get("foreign", ""))
                             for c in r.get("on", [])),
                    kind=(JoinKind(r["kind"])
                          if r.get("kind") in JoinKind._value2member_map_ else None),
                )
                for r in ph.get("relations", [])),
            # agg 读不出来就是 None，lint 会拒 —— 与 relation.kind 同一条。
            # 猜一个（比如默认 sum）等于替模型作者决定「这一列到底是什么」
            rollups=tuple(
                Rollup(
                    table=r.get("table", ""),
                    grain=tuple(r.get("grain") or ()),
                    measures=tuple(
                        RollupMeasure(
                            field=m.get("field", ""),
                            agg=(Agg(m["agg"]) if m.get("agg") in Agg._value2member_map_
                                 else None),
                            column=m.get("column", ""))
                        for m in r.get("measures", [])),
                )
                for r in ph.get("rollups", [])),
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
        grain=tuple(d.get("grain") or ()),
    )
