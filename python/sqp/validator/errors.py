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
    ORDER_BY_REF_UNKNOWN = "ORDER_BY_REF_UNKNOWN"
    LIMIT_EXCEEDS_MAX = "LIMIT_EXCEEDS_MAX"
    OFFSET_EXCEEDS_MAX = "OFFSET_EXCEEDS_MAX"
    OPTIONS_EXCEED_CEILING = "OPTIONS_EXCEED_CEILING"
    UNKNOWN_FIELD = "UNKNOWN_FIELD"

    # 投影
    FIELD_NOT_FOUND = "FIELD_NOT_FOUND"
    FIELD_NOT_SELECTABLE = "FIELD_NOT_SELECTABLE"
    KIND_MISMATCH = "KIND_MISMATCH"
    AGG_NOT_ALLOWED = "AGG_NOT_ALLOWED"
    GRANULARITY_ON_NON_TEMPORAL = "GRANULARITY_ON_NON_TEMPORAL"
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
    RELATIVE_TZ_REQUIRED = "RELATIVE_TZ_REQUIRED"
    LITERAL_MALFORMED = "LITERAL_MALFORMED"

    # 紧凑绑定（query string）
    COMPACT_SYNTAX_ERROR = "COMPACT_SYNTAX_ERROR"
    COMPACT_UNSUPPORTED = "COMPACT_UNSUPPORTED"
    COMPACT_UNKNOWN_MODIFIER = "COMPACT_UNKNOWN_MODIFIER"

    # 扩展运算符
    EXTENSION_OP_UNDECLARED = "EXTENSION_OP_UNDECLARED"
    EXTENSION_ARITY_MISMATCH = "EXTENSION_ARITY_MISMATCH"
    RESERVED_OP_NAME = "RESERVED_OP_NAME"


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
