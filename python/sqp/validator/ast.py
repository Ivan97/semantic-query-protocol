"""查询 AST。与 Java 侧的 sealed interface + record 层次一一对应。

两个实现刻意保持结构同构，这样任何一方的规则变更都能被逐行对照，
而不是靠「应该差不多」来维系一致性。
"""

from __future__ import annotations

from dataclasses import dataclass, field as dc_field
from enum import Enum


class ValueType(str, Enum):
    STRING = "string"
    INT = "int"
    DECIMAL = "decimal"
    BOOL = "bool"
    DATE = "date"
    TIMESTAMP = "timestamp"
    NULL = "null"
    RELATIVE = "relative"


class FieldKind(str, Enum):
    DIMENSION = "dimension"
    MEASURE = "measure"


class Agg(str, Enum):
    SUM = "sum"
    AVG = "avg"
    MIN = "min"
    MAX = "max"
    COUNT = "count"
    COUNT_DISTINCT = "countDistinct"


class Cluster(str, Enum):
    AUTO = "auto"
    TRUE = "true"
    FALSE = "false"


class Scope(str, Enum):
    PAGE = "page"
    ALL = "all"


# --------------------------------------------------------------------- 字面量


@dataclass(frozen=True, slots=True)
class Literal:
    """类型化字面量。

    值永远携带自己的类型，绝不裸传字符串。``Str("0001")`` 永远不会被推断成
    数字 1；``DECIMAL`` 以字符串承载，避免 JSON number（IEEE double）丢精度。
    """

    type: ValueType
    value: object = None
    anchor: str | None = None
    tz: str | None = None  # RELATIVE 专用，必填


# ----------------------------------------------------------------------- 边界


@dataclass(frozen=True, slots=True)
class BoundValue:
    literal: Literal


@dataclass(frozen=True, slots=True)
class Unbounded:
    """显式声明这一侧无界。对应 JSON 中的 ``"upper": null``。

    「键根本没提供」不在本类型的表达范围内 —— 那是一个错误，
    由读取器报 BETWEEN_BOUND_MISSING，压根不会构造出 Between 节点。
    """


Bound = BoundValue | Unbounded


# ----------------------------------------------------------------------- 谓词


@dataclass(frozen=True, slots=True)
class And:
    """n 元合取。operands 为空表示恒真 —— 有定义，不是未定义行为。"""

    operands: tuple = ()


@dataclass(frozen=True, slots=True)
class Or:
    """n 元析取。operands 为空表示恒假。"""

    operands: tuple = ()


@dataclass(frozen=True, slots=True)
class Not:
    operand: object = None


@dataclass(frozen=True, slots=True)
class Comparison:
    field: str
    op: str  # eq | ne | gt | gte | lt | lte
    value: Literal

    def op_name(self) -> str:
        return self.op


@dataclass(frozen=True, slots=True)
class InList:
    field: str
    negated: bool
    values: tuple = ()

    def op_name(self) -> str:
        return "notIn" if self.negated else "in"


@dataclass(frozen=True, slots=True)
class Between:
    field: str
    lower: Bound
    upper: Bound
    lower_inclusive: bool = True
    upper_inclusive: bool = False

    def op_name(self) -> str:
        return "between"


@dataclass(frozen=True, slots=True)
class NullCheck:
    field: str
    negated: bool = False

    def op_name(self) -> str:
        return "isNotNull" if self.negated else "isNull"


@dataclass(frozen=True, slots=True)
class TextMatch:
    field: str
    op: str  # like | startsWith | endsWith
    pattern: str
    escape: str | None = None
    ignore_case: bool = False

    def op_name(self) -> str:
        return self.op


@dataclass(frozen=True, slots=True)
class Extension:
    """扩展运算符。名字必须落在 ``x:`` 命名空间下，且必须在模型的
    operators 中声明元数与值类型，否则校验器与前端都无法处理它。"""

    field: str
    op: str
    args: tuple = ()

    def op_name(self) -> str:
        return self.op


Leaf = Comparison | InList | Between | NullCheck | TextMatch | Extension
Predicate = And | Or | Not | Leaf


# ----------------------------------------------------------------------- 投影


@dataclass(frozen=True, slots=True)
class DimensionProjection:
    field: str
    alias: str
    granularity: str | None = None
    fill_mode: str | None = None
    fill_range: str | None = None


@dataclass(frozen=True, slots=True)
class MeasureProjection:
    measure: str
    alias: str
    agg: Agg | None = None
    where: Predicate | None = None
    compare_offset: str | None = None
    compare_output: str | None = None
    scope: Scope = Scope.PAGE


Projection = DimensionProjection | MeasureProjection


# ----------------------------------------------------------------------- 查询


@dataclass(frozen=True, slots=True)
class OrderBy:
    ref: str
    direction: str = "asc"
    nulls: str | None = None


@dataclass(frozen=True, slots=True)
class Page:
    limit: int = 0
    cursor: str | None = None


@dataclass(frozen=True, slots=True)
class RequestContext:
    tenant: str | None = None
    actor: str | None = None
    purpose: str | None = None


@dataclass(frozen=True, slots=True)
class HintValue:
    """执行提示的值。

    带类型标签而不是裸 object —— **无类型正是自由透传的形状**，
    而自由透传正是这套机制要消灭的东西。
    """

    type: str   # "int" | "bool" | "string"
    value: object


@dataclass(frozen=True, slots=True)
class QueryOptions:
    wait_ms: int = 0
    timeout_ms: int = 0
    max_bytes_scanned: int = 0
    #: 执行提示。名字与取值必须在引擎画像中声明，否则拒绝。
    hints: tuple = ()   # tuple[(name, HintValue), ...]，保持顺序以便报错稳定


@dataclass(frozen=True, slots=True)
class Query:
    """一次查询。自足的值对象。

    三段职责严格分离：语义（model/select/where/order_by/page）决定结果是什么，
    身份（context）决定能看到什么，执行（options）决定怎么算 —— 永不改变结果。
    """

    model: str
    select: tuple = ()
    where: Predicate | None = None
    order_by: tuple = ()
    page: Page = dc_field(default_factory=Page)
    context: RequestContext | None = None
    options: QueryOptions = dc_field(default_factory=QueryOptions)
