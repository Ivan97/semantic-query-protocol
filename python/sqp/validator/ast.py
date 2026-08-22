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

    def rollup_agg(self) -> "Agg | None":
        """把**已经聚合过一次**的值再聚一次，用哪个算子。``None`` 表示**聚不了**。

        两处读它：预聚合选表（这张表存的和能不能再合）与 ``scope=all``
        （各组的结果能不能合成全量合计）—— 两处解决的是同一个问题。

        实测（``hotel_trade`` 10 行 → 按 (city, order_time) 预聚合 8 组）::

            sum            SUM      7500          —
            max            MAX      1200          —
            count          【SUM】  10            再 COUNT 一次得到 8（数的是组数）
            avg            不能     北京 750      对平均再平均得到 666.67
            countDistinct  不能     3             把各组去重数加起来得到 9

        ``count`` 那一行值得单看：它**能**上卷，但**不是用它自己**。
        「上卷算子等于原算子」这个想当然的写法，六个里只有这一个会翻车。
        """
        if self in (Agg.SUM, Agg.COUNT):
            return Agg.SUM
        if self is Agg.MIN:
            return Agg.MIN
        if self is Agg.MAX:
            return Agg.MAX
        return None

    def rolls_up(self) -> bool:
        """能不能从「已经聚合过一次的值」再算出来。"""
        return self.rollup_agg() is not None


class Ret(str, Enum):
    """返回类型的求法。多态只此一种，不做泛化 —— 泛化的代价是两边校验器都要跟着长。"""

    STRING = "string"
    FIRST_ARG = "firstArg"


class ArgRule(str, Enum):
    """实参形态约束。最后一条规则对变参函数的多余实参重复适用。"""

    ANY = "any"
    #: 必须是对一个**非计算**字段的引用。
    FIELD = "field"
    CONST_STRING = "constString"
    #: ``$.a.b`` 子集：``$`` 起头，一到多段 ``.标识符``。数组下标与通配符不在闭集内。
    CONST_JSON_PATH = "constJsonPath"
    CONST_POSITIVE_INT = "constPositiveInt"
    CONST_NON_NEGATIVE_INT = "constNonNegativeInt"


class Fn(str, Enum):
    """中性函数闭集。用于模型的**计算字段**，永远不出现在请求里。

    **这个枚举不是、也不该是各引擎函数库的并集。** MySQL、Postgres、MaxCompute
    各有几百个内建函数，穷举既做不到也没有意义 —— 绝大多数函数的参数**由模型决定
    而不是由调用方决定**（JSON 路径、拼接规则、正则、大小写归一），这类函数根本
    不需要协议名字，写进逐方言绑定就够了，且零协议代价。

    入场券，三条全部满足才配拥有中性名字：

    1. 至少两个引擎有**语义等价**的原生实现 —— 是「等价」不是「能凑出来」
    2. 模型作者确实需要同一份模型定义跑在多个引擎上
    3. 语义能被精确写死：返回类型、NULL 行为、边界行为

    拿不准就**不进**。代价不对称：进闭集是永久的协议兼容包袱，
    而逐方言绑定是局部的、可回收的。

    ``SPLIT_PART`` 是留在这里的活体反例：Postgres 与 MaxCompute 原生有，
    MySQL 只能用 ``SUBSTRING_INDEX`` 凑 —— 而 ``split_part('a,b,c', ',', 5)``
    给空串、那套凑法给 ``'c'``。不等价，所以 MySQL 声明 unsupported 而不是
    emulated，模型带这个字段就在加载期被拒。

    完整语义与理由见 Java 侧 ``dev.sqp.model.Fn``，两边逐条对应。
    """

    JSON_EXTRACT = "jsonExtract"
    CONCAT = "concat"
    SUBSTRING = "substring"
    LOWER = "lower"
    UPPER = "upper"
    COALESCE = "coalesce"
    SPLIT_PART = "splitPart"

    @property
    def min_arity(self) -> int:
        return _FN_SPEC[self][0]

    @property
    def max_arity(self) -> int:
        """-1 表示变参。"""
        return _FN_SPEC[self][1]

    @property
    def ret(self) -> Ret:
        return _FN_SPEC[self][2]

    def rule_at(self, i: int) -> ArgRule:
        """第 i 个实参适用的规则；变参函数用最后一条。"""
        rules = _FN_SPEC[self][3]
        return rules[min(i, len(rules) - 1)]

    def arity_ok(self, n: int) -> bool:
        return n >= self.min_arity and (self.max_arity < 0 or n <= self.max_arity)

    def arity_text(self) -> str:
        if self.max_arity < 0:
            return f"at least {self.min_arity}"
        if self.min_arity == self.max_arity:
            return str(self.min_arity)
        return f"{self.min_arity}..{self.max_arity}"


#: (最小元数, 最大元数 / -1 变参, 返回类型, 实参规则)。与 Java 侧 Fn 的枚举常量逐条对应。
_FN_SPEC: dict[Fn, tuple] = {
    Fn.JSON_EXTRACT: (2, 2, Ret.STRING, (ArgRule.FIELD, ArgRule.CONST_JSON_PATH)),
    Fn.CONCAT: (2, -1, Ret.STRING, (ArgRule.ANY,)),
    Fn.SUBSTRING: (3, 3, Ret.STRING,
                   (ArgRule.ANY, ArgRule.CONST_POSITIVE_INT, ArgRule.CONST_NON_NEGATIVE_INT)),
    Fn.LOWER: (1, 1, Ret.STRING, (ArgRule.ANY,)),
    Fn.UPPER: (1, 1, Ret.STRING, (ArgRule.ANY,)),
    Fn.COALESCE: (2, -1, Ret.FIRST_ARG, (ArgRule.ANY,)),
    Fn.SPLIT_PART: (3, 3, Ret.STRING,
                    (ArgRule.ANY, ArgRule.CONST_STRING, ArgRule.CONST_POSITIVE_INT)),
}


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
    """一个维度投影。

    ``granularity`` 是时间**截断**（``month`` → ``2026-01-01``，保留年份，date 类型），
    ``date_part`` 是时间**抽取**（``monthOfYear`` → ``1``，丢掉年份，int 类型）。
    两者互斥，校验器报 ``DATE_PART_WITH_GRANULARITY``；这里不拦，
    因为协议的约定是把问题作为 violation 一次报全，不是在绑定层炸掉。
    """

    field: str
    alias: str
    granularity: str | None = None
    fill_mode: str | None = None
    fill_range: str | None = None
    date_part: str | None = None

    @property
    def is_bucketed(self) -> bool:
        """截断与抽取二者之一是否存在 —— 判「投影的是不是裸列」用它。"""
        return self.granularity is not None or self.date_part is not None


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
