"""错误模型。

错误码是跨语言的协议契约：Java 与 Python 实现必须给出完全一致的取值。
刻意用字符串常量而非 Enum，这样「新增码不需要各端同步升级」才成立 ——
未知码按 category 降级处理即可。
"""

from __future__ import annotations

from dataclasses import dataclass
from enum import Enum


class ErrorCategory(Enum):
    """错误类别。同时映射到 HTTP 状态码与 gRPC status code，
    让哑客户端和中间代理也能正确处理，而不必理解业务错误码。"""

    INVALID_REQUEST = ("INVALID_REQUEST", 400, "INVALID_ARGUMENT", False)
    PERMISSION_DENIED = ("PERMISSION_DENIED", 403, "PERMISSION_DENIED", False)
    RESOURCE_EXHAUSTED = ("RESOURCE_EXHAUSTED", 429, "RESOURCE_EXHAUSTED", True)
    #: 乐观并发失败 —— 你读到的那一版已经被别人改过了。
    #:
    #: **可重试，而且是这个枚举里唯一「重试的正确做法不是原样重发」的那个**：
    #: 重读、把自己的改动叠上去、再写一次。原样重发只会再冲突一次。
    #:
    #: 没有它的话，版本冲突只能挤进 INVALID_REQUEST/400 —— 而 400 的含义是
    #: 「你的请求本身有毛病」，会让调用方去检查参数，那是完全错误的方向。
    CONFLICT = ("CONFLICT", 409, "ABORTED", True)
    TIMEOUT = ("TIMEOUT", 504, "DEADLINE_EXCEEDED", True)
    UNAVAILABLE = ("UNAVAILABLE", 503, "UNAVAILABLE", True)
    INTERNAL = ("INTERNAL", 500, "INTERNAL", False)

    def __init__(self, wire: str, http_status: int, grpc_code: str, retryable: bool):
        self.wire = wire
        self.http_status = http_status
        self.grpc_code = grpc_code
        # 调用方不必靠猜：参数写错重试一万次没用，集群抖动重试一次就好。
        self.retryable = retryable


class ErrorCode:
    """稳定错误码。只增不改 —— 一旦发布，调用方就可能在上面写了分支逻辑。"""

    # 请求级
    MODEL_NOT_FOUND = "MODEL_NOT_FOUND"
    CONTEXT_REQUIRED = "CONTEXT_REQUIRED"
    SELECT_EMPTY = "SELECT_EMPTY"
    DUPLICATE_ALIAS = "DUPLICATE_ALIAS"
    #: 输出别名是空串。as 缺省时读取器拿字段名填上，所以空别名只能是显式写的。
    #: MySQL 收下并给出一个无名列，Postgres 直接报 zero-length delimited identifier ——
    #: 不拦就等于放行一条「一个引擎跑得通、另一个跑不通」的查询。
    ALIAS_EMPTY = "ALIAS_EMPTY"
    ORDER_BY_REF_UNKNOWN = "ORDER_BY_REF_UNKNOWN"
    LIMIT_EXCEEDS_MAX = "LIMIT_EXCEEDS_MAX"
    OFFSET_EXCEEDS_MAX = "OFFSET_EXCEEDS_MAX"
    OPTIONS_EXCEED_CEILING = "OPTIONS_EXCEED_CEILING"
    UNKNOWN_FIELD = "UNKNOWN_FIELD"

    # 投影
    FIELD_NOT_FOUND = "FIELD_NOT_FOUND"
    FIELD_NOT_SELECTABLE = "FIELD_NOT_SELECTABLE"
    KIND_MISMATCH = "KIND_MISMATCH"
    #: 维度声明了不可分组，却出现在 select 里。投影一个维度**就是**按它分组 ——
    #: 协议里没有不聚合的模式。典型用途是高基数敏感字段：手机号可按精确值过滤，
    #: 但不能作为分组键（那等于把全部手机号枚举出来）。
    FIELD_NOT_GROUPABLE = "FIELD_NOT_GROUPABLE"
    AGG_NOT_ALLOWED = "AGG_NOT_ALLOWED"
    GRANULARITY_ON_NON_TEMPORAL = "GRANULARITY_ON_NON_TEMPORAL"
    DATE_PART_ON_NON_TEMPORAL = "DATE_PART_ON_NON_TEMPORAL"
    #: 同一投影上既截断又抽取。不替调用方挑一个 —— 两者返回的类型都不一样，
    #: 挑错了结果是另一回事，而请求看上去是成功的。
    DATE_PART_WITH_GRANULARITY = "DATE_PART_WITH_GRANULARITY"
    #: hourOfDay 打在一个没有时分的字段上。放行的话每一行都落进 0 点那个桶 ——
    #: 一个看着完全像真数据的结果。
    DATE_PART_REQUIRES_TIMESTAMP = "DATE_PART_REQUIRES_TIMESTAMP"
    PROJECTION_KIND_MISSING = "PROJECTION_KIND_MISSING"

    # 谓词
    PREDICATE_TYPE_MISSING = "PREDICATE_TYPE_MISSING"
    PREDICATE_TYPE_UNKNOWN = "PREDICATE_TYPE_UNKNOWN"
    FIELD_NOT_FILTERABLE = "FIELD_NOT_FILTERABLE"
    OP_NOT_ALLOWED_ON_FIELD = "OP_NOT_ALLOWED_ON_FIELD"
    VALUE_TYPE_MISMATCH = "VALUE_TYPE_MISMATCH"
    IN_LIST_EMPTY = "IN_LIST_EMPTY"
    BETWEEN_BOUND_MISSING = "BETWEEN_BOUND_MISSING"
    BETWEEN_BOTH_UNBOUNDED = "BETWEEN_BOTH_UNBOUNDED"
    NOT_MISSING_OPERAND = "NOT_MISSING_OPERAND"
    LIKE_ESCAPE_REQUIRED = "LIKE_ESCAPE_REQUIRED"
    #: 聚合之后求值的条件里引用了一个不是分组键的维度。典型形态是 OR 跨层：
    #: ``city = '北京' OR SUM(gmv) >= 500`` —— OR 没法把两层拆开，整个条件只能在
    #: 聚合之后求值，而那时 city 已经不存在了，除非它本身就是分组键。
    #: 两个引擎都会拒绝生成出来的 SQL，既然结局一定是报错，就该在校验期说清楚。
    DIMENSION_NOT_IN_GROUP_BY = "DIMENSION_NOT_IN_GROUP_BY"
    RELATIVE_TZ_REQUIRED = "RELATIVE_TZ_REQUIRED"
    LITERAL_MALFORMED = "LITERAL_MALFORMED"

    # 值域与时间语义
    #: 枚举字段出现了未定义的取值。绝不静默丢弃 —— 那会让查询悄悄换一种语义执行。
    ENUM_VALUE_UNKNOWN = "ENUM_VALUE_UNKNOWN"
    DURATION_MALFORMED = "DURATION_MALFORMED"
    ANCHOR_UNKNOWN = "ANCHOR_UNKNOWN"
    TIMEZONE_UNKNOWN = "TIMEZONE_UNKNOWN"

    # 物理绑定
    #: 模型声明了必需分区键，但查询没有能裁剪它的谓词。
    PARTITION_FILTER_REQUIRED = "PARTITION_FILTER_REQUIRED"

    #: compare 没有可平移的时间边界 —— 两期扫同一批行，ratio 恒等于 1。
    #: 那是一个看着完全正常的错答案，所以校验期就拒。
    COMPARE_REQUIRES_TIME_BOUND = "COMPARE_REQUIRES_TIME_BOUND"
    #: 多个时间字段都被限定，说不清平移哪一个。说不清就报错，别猜。
    COMPARE_TIME_AXIS_AMBIGUOUS = "COMPARE_TIME_AXIS_AMBIGUOUS"

    # 引擎能力
    CAPABILITY_NOT_SUPPORTED = "CAPABILITY_NOT_SUPPORTED"

    # 模型定义 lint（不是查询错误 —— 这些在模型加载期就该被发现）
    #: 模型文档根本读不成一个 ModelSpec。读取器对十来种畸形写法是直接抛的
    #: （函数名拼错、fn 与 bindings 同时出现或都不出现、常量用了 date）——
    #: 那适合启动期，但 LintModel 面对的是模型作者，接口必须永不抛、
    #: 一律返回 violation。这个码就是那层转换的落点。
    MODEL_UNPARSEABLE = "MODEL_UNPARSEABLE"
    #: 关系缺了必需的东西：名字、目标表、或连接列对。
    MODEL_RELATION_INCOMPLETE = "MODEL_RELATION_INCOMPLETE"
    #: 关系没声明 kind。没有默认值是刻意的：inner 与 left 的差别是会不会静默丢行。
    MODEL_RELATION_KIND_MISSING = "MODEL_RELATION_KIND_MISSING"
    #: 两条关系重名。field.from 靠名字指过去，重名就指不准。
    MODEL_RELATION_DUPLICATE_NAME = "MODEL_RELATION_DUPLICATE_NAME"
    #: on.local 指向一个模型里不存在的字段。
    MODEL_RELATION_LOCAL_UNKNOWN = "MODEL_RELATION_LOCAL_UNKNOWN"
    #: 字段的 from 指向一条不存在的关系——那一列取不出来。
    MODEL_FIELD_FROM_UNKNOWN = "MODEL_FIELD_FROM_UNKNOWN"
    #: grain 里的字段名在模型里不存在。粒度是后面一整串推导的地基
    #: （关系的 cardinality、预聚合表能不能用、countDistinct 数的是什么），
    #: 指向一个不存在的字段等于地基是空的。
    MODEL_GRAIN_FIELD_UNKNOWN = "MODEL_GRAIN_FIELD_UNKNOWN"
    #: grain 里放了一个指标。指标是被聚合的量，不是行的标识。
    MODEL_GRAIN_NOT_A_DIMENSION = "MODEL_GRAIN_NOT_A_DIMENSION"
    #: grain 里同一个字段出现两次。多半是复制粘贴，而且会让粒度看起来更细。
    MODEL_GRAIN_DUPLICATE_FIELD = "MODEL_GRAIN_DUPLICATE_FIELD"
    MODEL_DUPLICATE_FIELD = "MODEL_DUPLICATE_FIELD"
    MODEL_AGG_ON_DIMENSION = "MODEL_AGG_ON_DIMENSION"
    MODEL_GROUPABLE_MEASURE = "MODEL_GROUPABLE_MEASURE"
    MODEL_MEASURE_NOT_AGGREGATABLE = "MODEL_MEASURE_NOT_AGGREGATABLE"
    MODEL_DEFAULT_AGG_NOT_ALLOWED = "MODEL_DEFAULT_AGG_NOT_ALLOWED"
    MODEL_TEMPORAL_TYPE_MISMATCH = "MODEL_TEMPORAL_TYPE_MISMATCH"
    MODEL_UNDECLARED_EXTENSION_OP = "MODEL_UNDECLARED_EXTENSION_OP"
    MODEL_OPERATOR_ARITY_MISMATCH = "MODEL_OPERATOR_ARITY_MISMATCH"
    MODEL_PARTITION_FIELD_UNKNOWN = "MODEL_PARTITION_FIELD_UNKNOWN"
    #: 必需分区键指向的字段不可过滤或无可裁剪运算符 —— 该模型每次查询都会被拒。
    MODEL_PARTITION_FIELD_UNUSABLE = "MODEL_PARTITION_FIELD_UNUSABLE"
    MODEL_HINT_NAME_RESERVED = "MODEL_HINT_NAME_RESERVED"
    MODEL_HINT_RANGE_ON_NON_INT = "MODEL_HINT_RANGE_ON_NON_INT"
    MODEL_HINT_VALUES_ON_NON_STRING = "MODEL_HINT_VALUES_ON_NON_STRING"
    MODEL_HINT_RANGE_INVERTED = "MODEL_HINT_RANGE_INVERTED"
    #: 计算字段用了一个本引擎未声明支持的中性函数。装载期就该拒绝，别拖到运行期报语法错。
    MODEL_FUNCTION_NOT_SUPPORTED = "MODEL_FUNCTION_NOT_SUPPORTED"
    MODEL_FUNCTION_ARITY_MISMATCH = "MODEL_FUNCTION_ARITY_MISMATCH"
    MODEL_FUNCTION_ARG_INVALID = "MODEL_FUNCTION_ARG_INVALID"
    #: expr 算出来的类型与字段声明的 type 不符 —— 结果集里那一列会是另一种东西。
    MODEL_EXPR_TYPE_MISMATCH = "MODEL_EXPR_TYPE_MISMATCH"
    #: ``expr.column`` 指向的物理列有问题。最要紧的一条是**不许指向分区列**：
    #: 分区列需要按 PartitionKey.format 做值格式化，绕过去就跳过了那一步 ——
    #: SQL 合法、执行成功、一行都查不到。
    MODEL_EXPR_COLUMN_INVALID = "MODEL_EXPR_COLUMN_INVALID"
    #: 逐方言绑定里没有当前引擎的那一份 —— 这个模型装不到这个引擎上。
    MODEL_EXPR_BINDING_MISSING = "MODEL_EXPR_BINDING_MISSING"

    # 执行提示
    #: hint 未在引擎画像中声明。默认拒绝，绝不自由透传。
    HINT_NOT_DECLARED = "HINT_NOT_DECLARED"
    HINT_TYPE_MISMATCH = "HINT_TYPE_MISMATCH"
    HINT_OUT_OF_RANGE = "HINT_OUT_OF_RANGE"

    # 紧凑绑定（query string）
    COMPACT_SYNTAX_ERROR = "COMPACT_SYNTAX_ERROR"
    COMPACT_UNSUPPORTED = "COMPACT_UNSUPPORTED"
    COMPACT_UNKNOWN_MODIFIER = "COMPACT_UNKNOWN_MODIFIER"

    # 扩展运算符
    EXTENSION_OP_UNDECLARED = "EXTENSION_OP_UNDECLARED"
    EXTENSION_ARITY_MISMATCH = "EXTENSION_ARITY_MISMATCH"
    RESERVED_OP_NAME = "RESERVED_OP_NAME"

    #: scope=all 配了一个**合不起来**的聚合（avg / countDistinct）。
    #:
    #: 全量合计的算法是「分组算一遍，再把各组的结果合一次」：SUM(SUM(gmv)) OVER ()。
    #: 而 avg 合不了 —— 各组平均的平均不是总体平均（750 vs 666.67）；
    #: countDistinct 同理（3 vs 9）。
    #:
    #: **刻意不复用 CAPABILITY_NOT_SUPPORTED**：那个码的含义是「这个引擎做不到」，
    #: 会让调用方去换个引擎试 —— 而换哪个引擎都一样，是这个组合本身算不出来。
    SCOPE_ALL_AGG_NOT_COMPOSABLE = "SCOPE_ALL_AGG_NOT_COMPOSABLE"

    # —— 预聚合表（rollup）——

    #: 预聚合表缺了必需的东西：表名、grain、或 measures。
    MODEL_ROLLUP_INCOMPLETE = "MODEL_ROLLUP_INCOMPLETE"

    #: 预聚合表的 grain 指向一个模型里不存在的字段。
    MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN = "MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN"

    #: 预聚合表的 grain 里放了一个指标。分组键只能是维度。
    MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION = "MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION"

    #: 预聚合表的 grain 里放了一个**计算字段**。计算字段的值是从别的列算出来的，
    #: 而预聚合表里**没有那些原料列**。放行的话生成的 SQL 会引用一个不存在的列 ——
    #: 那还算好的，因为它会报错；真正糟的是 expr.column 那种改名映射：
    #: 列名碰巧存在，值却是另一回事。
    MODEL_ROLLUP_GRAIN_COMPUTED = "MODEL_ROLLUP_GRAIN_COMPUTED"

    #: 预聚合表声明的度量在模型里不存在。
    MODEL_ROLLUP_MEASURE_UNKNOWN = "MODEL_ROLLUP_MEASURE_UNKNOWN"

    #: 预聚合表把一个维度声明成了度量列。
    MODEL_ROLLUP_MEASURE_NOT_A_MEASURE = "MODEL_ROLLUP_MEASURE_NOT_A_MEASURE"

    #: 预聚合表的某一列没声明 agg。**没有默认值是刻意的**，与 relation.kind 同一条：
    #: 一列 gmv_x 到底存的是和还是最大值，只有作者知道。猜错了是静默算错。
    MODEL_ROLLUP_AGG_MISSING = "MODEL_ROLLUP_AGG_MISSING"

    #: 预聚合表声明了一个**上卷不了**的聚合（avg / countDistinct）。
    #: 存下来也用不上：从各组的平均再求平均不等于总体平均（750 vs 666.67），
    #: 把各组的去重数加起来更不等于总体去重数（3 vs 9）。
    #: **直接拒绝而不是静默忽略** —— 一个不生效的声明比没有声明更糟。
    MODEL_ROLLUP_AGG_NOT_ROLLABLE = "MODEL_ROLLUP_AGG_NOT_ROLLABLE"

    #: 预聚合表声明的聚合不在该度量的 allowedAggs 里 —— 这一列永远没人用。
    MODEL_ROLLUP_AGG_NOT_ALLOWED = "MODEL_ROLLUP_AGG_NOT_ALLOWED"

    # —— 控制面写入 ——

    #: 模型名不符合规则。来自实测：``Trade`` 与 ``tràde`` 在 MySQL 默认排序规则下
    #: **都是 trade 的重复**，在 Postgres 下是三个不同的模型 ——
    #: 同一次写入，一边报冲突、一边建了个新模型，而两边都不报错。
    #: 所以「两个模型是不是同一个」不能交给存储的排序规则决定。
    MODEL_NAME_INVALID = "MODEL_NAME_INVALID"

    #: ``UpdateModel`` 指定的名字与文档里的 ``name`` 不一致。不拦的话，
    #: 一份被改了名的文档会去**覆盖另一个模型** —— 只要那个模型的版本号碰巧
    #: 对得上（两个都是版本 1 时相当常见）。改名是 delete + create。
    MODEL_NAME_MISMATCH = "MODEL_NAME_MISMATCH"

    #: ``CreateModel`` 的名字已经被占用了。
    MODEL_ALREADY_EXISTS = "MODEL_ALREADY_EXISTS"

    #: 乐观并发失败。类别是 CONFLICT，**可重试** —— 但正确的重试是
    #: 「重读、合并、再写」，不是原样重发。
    MODEL_VERSION_CONFLICT = "MODEL_VERSION_CONFLICT"

    #: 改/删没带版本号。没有「无条件写入」这个选项是刻意的：
    #: 它会在「别人刚改过、你没看见」时**静默生效**。
    MODEL_VERSION_REQUIRED = "MODEL_VERSION_REQUIRED"


class WarningCode:
    """稳定告警码。与 :class:`ErrorCode` 同样只增不改。"""

    #: 引擎不原生支持该能力，但能等价模拟。查询会跑，实现方式与预期不同。
    CAPABILITY_EMULATED = "CAPABILITY_EMULATED"
    #: 结果被截断。任何截断都必须显式说出来。
    RESULT_TRUNCATED = "RESULT_TRUNCATED"
    #: 行级安全过滤已生效。
    ROW_FILTER_APPLIED = "ROW_FILTER_APPLIED"
    #: 指标已废弃。
    MEASURE_DEPRECATED = "MEASURE_DEPRECATED"
    #: 多事实表关联可能导致扇出重复计数。
    FANOUT_RISK = "FANOUT_RISK"
    #: 引擎画像未覆盖全部能力，未声明的默认视为不支持。
    MODEL_CAPABILITY_INCOMPLETE = "MODEL_CAPABILITY_INCOMPLETE"
    #: 关系没声明目标表的 grain，因此基数只能保守地按一对多处理。
    #: 说不出「目标表一行代表什么」，就没有依据断言「最多匹配一行」。
    #: 这一条不是恒响的：只在模型真的声明了关系、且那条关系缺 grain 时才发。
    MODEL_RELATION_GRAIN_UNDECLARED = "MODEL_RELATION_GRAIN_UNDECLARED"


@dataclass(frozen=True, slots=True)
class ValidationWarning:
    """校验期告警：不致命，但调用方必须知道。

    它让「能用但有问题」这一大类状态有地方可说 —— 否则它们要么被静默吞掉，
    要么被迫升级成错误。能力模拟是最典型的用例：查询能跑，但底下换了一种
    实现方式，调用方有权知道。
    """

    code: str
    target: str
    message: str

    def key(self) -> str:
        return f"{self.code} @ {self.target}"


@dataclass(frozen=True, slots=True)
class Violation:
    """一条校验失败。

    ``target`` 是指向请求体中出错位置的 JSON Pointer，例如 ``/select/2/measure``。
    这是把「报错」从一段文字变成可交互对象的关键：BI 前端拿到它就能直接
    高亮那一个筛选条件，而不是弹一个用户看不懂的字符串。
    """

    code: str
    target: str
    message: str
    category: ErrorCategory = ErrorCategory.INVALID_REQUEST
    retryable: bool = False

    def key(self) -> str:
        """用于跨实现比对的稳定标识。"""
        return f"{self.code} @ {self.target}"

    def __str__(self) -> str:  # pragma: no cover - 便于调试
        return self.key()


class Violations:
    """违规收集器。

    刻意收集全部问题而非首个即抛：调用方修一个错、重试、再撞下一个错，
    是很糟糕的开发体验，对需要一次性标出所有出错筛选条件的 BI 前端尤其如此。
    """

    __slots__ = ("_items",)

    def __init__(self) -> None:
        self._items: list[Violation] = []

    def add(self, code: str, target: str, message: str,
            category: ErrorCategory = ErrorCategory.INVALID_REQUEST) -> None:
        self._items.append(Violation(code, target, message, category, category.retryable))

    @property
    def items(self) -> list[Violation]:
        return list(self._items)

    def __bool__(self) -> bool:
        return bool(self._items)

    def __len__(self) -> int:
        return len(self._items)


def ptr(base: str, segment: str) -> str:
    """RFC 6901 JSON Pointer 构造。"""
    return f"{base}/{segment.replace('~', '~0').replace('/', '~1')}"


def ptr_idx(base: str, i: int) -> str:
    return f"{base}/{i}"


ROOT = ""
