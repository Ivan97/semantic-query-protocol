"""紧凑绑定（query string）解析器。

协议有两种绑定，一个语义模型：

* **规范形式**（Canonical JSON）—— 完整、无歧义、可校验
* **紧凑形式**（query string）—— 表达力是规范形式的 **真子集**，
  用于仪表盘链接、调试、curl

存在的理由很实际：一个正确但难写的协议会被调用方绕过 —— 他们会自己包一层
「更好用」的封装，而那层封装往往把辛苦建立的保证又拆掉了。规范形式表达
``age > 20`` 要三十多个字符的嵌套 JSON，紧凑形式只要 ``?age=20&age.op=gt``。

四条规则：

1. 紧凑 → 规范是**确定性全函数**：单向、无损、同一输入必然产出同一结果
2. 紧凑**严格更弱**。表达不了就报错，**绝不猜测**
3. 严格模式：未知修饰符一律报错
4. ``?echo=canonical`` 返回脱糖后的规范查询，可平滑升级到规范形式

词法约定**不可配置** —— 可配置的分隔符会让同一条链接在不同部署下含义不同，
可分享性随之消失。

值的类型一律由模型 schema 决定，**绝不从字面量猜**：``?seller_nick=0001``
在 schema 声明为 string 时就是字符串 ``"0001"``，不会变成数字 1。
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from urllib.parse import parse_qsl

from .ast import FieldKind, ValueType
from .core import QueryValidator
from .errors import ErrorCode, Violation, Violations
from .spec import ModelRegistry, ModelSpec

#: 保留参数名。其余参数一律视为字段过滤条件。
RESERVED = frozenset({
    "select", "orderBy", "limit", "cursor",
    "tenant", "actor", "purpose",
    "waitMs", "timeoutMs", "maxBytesScanned",
    "echo",
})

#: 字段可用的修饰符。
MODIFIERS = frozenset({"op", "ic", "escape"})

#: 无需值的运算符。
VALUELESS_OPS = frozenset({"isNull", "isNotNull"})

_GRANULARITIES = frozenset({"hour", "day", "week", "month", "quarter", "year"})
#: 时间抽取与截断共用 ``:`` 这一个槽位。两个名字集合不重叠，共用不会有歧义，
#: 而且**互斥是语法保证的** —— 紧凑形式里根本写不出「既截断又抽取」。
#: 规范形式是两个独立的键，那边的互斥得靠校验器。
_DATE_PARTS = frozenset({"hourOfDay", "dayOfWeek", "dayOfMonth", "dayOfYear",
                         "monthOfYear", "quarterOfYear"})
_AGGS = frozenset({"sum", "avg", "min", "max", "count", "countDistinct"})
_DIRECTIONS = frozenset({"asc", "desc"})
_NULLS = frozenset({"first", "last"})

_COMPARE_OPS = frozenset({"eq", "ne", "gt", "gte", "lt", "lte"})
_TEXT_OPS = frozenset({"like", "startsWith", "endsWith"})
_LIST_OPS = frozenset({"in", "notIn"})
_ALL_OPS = _COMPARE_OPS | _TEXT_OPS | _LIST_OPS | VALUELESS_OPS | {"between"}

_INT_RE = re.compile(r"^[+-]?\d+$")
_DECIMAL_RE = re.compile(r"^[+-]?(\d+(\.\d*)?|\.\d+)$")

#: 非字段类 JSON Pointer 到紧凑参数名的固定映射。
_STATIC_TARGETS = {
    "/model": "model",
    "/select": "select",
    "/orderBy": "orderBy",
    "/page/limit": "limit",
    "/page/cursor": "cursor",
    "/context": "actor",
    "/context/tenant": "tenant",
    "/context/actor": "actor",
    "/context/purpose": "purpose",
    "/options/waitMs": "waitMs",
    "/options/timeoutMs": "timeoutMs",
    "/options/maxBytesScanned": "maxBytesScanned",
}


@dataclass(frozen=True, slots=True)
class CompactResult:
    """解析 + 校验的结果。

    ``canonical`` 即 ``?echo=canonical`` 要返回的内容 —— 调用方可以把它复制走，
    从紧凑形式平滑升级到规范形式。
    """

    valid: bool
    canonical: dict | None
    violations: tuple[Violation, ...]

    @property
    def keys(self) -> list[str]:
        return sorted(v.key() for v in self.violations)


class CompactParser:
    __slots__ = ("registry", "validator")

    def __init__(self, registry: ModelRegistry) -> None:
        self.registry = registry
        self.validator = QueryValidator(registry)

    # ------------------------------------------------------------ entrypoint

    def parse(self, model_name: str, query_string: str) -> CompactResult:
        model = self.registry.get(model_name)
        v = Violations()

        pairs = parse_qsl(query_string, keep_blank_values=True)
        reserved, fields, order = self._bucket(pairs, v)
        if v:
            return CompactResult(False, None, tuple(v.items))

        canonical: dict = {"model": model_name}

        select = self._select(reserved.get("select"), model, v)
        if select is not None:
            canonical["select"] = select

        where, provenance = self._where(fields, order, model, v)
        if where is not None:
            canonical["where"] = where

        order_by = self._order_by(reserved.get("orderBy"), v)
        if order_by:
            canonical["orderBy"] = order_by

        page = self._page(reserved, v)
        if page:
            canonical["page"] = page

        canonical["context"] = {
            k: reserved[k] for k in ("tenant", "actor", "purpose") if k in reserved
        }

        options = self._options(reserved, v)
        if options:
            canonical["options"] = options

        if v:
            return CompactResult(False, canonical, tuple(v.items))

        # 脱糖成功，交给规范形式那一套校验器 —— 两种绑定共用同一套规则。
        result = self.validator.validate_json(canonical)
        if result.valid:
            return CompactResult(True, canonical, ())

        # 把 JSON Pointer 翻译回紧凑参数名，让报错指向用户实际写的东西。
        translated = tuple(
            Violation(x.code, _translate(x.target, provenance), x.message,
                      x.category, x.retryable)
            for x in result.violations
        )
        return CompactResult(False, canonical, translated)

    # --------------------------------------------------------------- 分桶

    def _bucket(self, pairs, v):
        """把参数分成保留参数与字段参数，并记录字段首次出现顺序。"""
        reserved: dict[str, str] = {}
        fields: dict[str, dict] = {}
        order: list[str] = []

        for key, value in pairs:
            if key in RESERVED:
                reserved[key] = value
                continue

            field, _, modifier = key.partition(".")
            if modifier and modifier not in MODIFIERS:
                v.add(ErrorCode.COMPACT_UNKNOWN_MODIFIER, key,
                      f'Unknown modifier ".{modifier}". Allowed: {sorted(MODIFIERS)}.')
                continue
            if not field:
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, key, "Empty parameter name.")
                continue

            slot = fields.setdefault(field, {})
            if field not in order:
                order.append(field)
            slot[modifier or "value"] = value

        return reserved, fields, order

    # -------------------------------------------------------------- select

    def _select(self, raw: str | None, model: ModelSpec | None, v: Violations):
        if raw is None or not raw.strip():
            v.add(ErrorCode.SELECT_EMPTY, "select",
                  "select is required in the compact binding.")
            return None

        out = []
        for item in _split_escaped(raw, ","):
            item = item.strip()
            if not item:
                continue
            if "=" in item:
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "select",
                      f'Custom aliases are not expressible in the compact binding ("{item}"). '
                      "Use the canonical form.")
                return None

            gran = agg = None
            name = item
            if "@" in item:
                name, _, agg = item.partition("@")
            elif ":" in item:
                name, _, gran = item.partition(":")

            spec = model.field(name) if model else None
            is_measure = spec is not None and spec.kind is FieldKind.MEASURE

            is_granularity = gran is not None and gran in _GRANULARITIES
            is_date_part = gran is not None and gran in _DATE_PARTS
            if gran is not None:
                if not is_granularity and not is_date_part:
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "select",
                          f'Unknown time bucket "{gran}". '
                          f'Truncation: {sorted(_GRANULARITIES)}; '
                          f'extraction: {sorted(_DATE_PARTS)}.')
                    return None
                if is_measure:
                    v.add(ErrorCode.COMPACT_UNSUPPORTED, "select",
                          f'Time bucketing applies to dimensions only; "{name}" is a measure.')
                    return None

            if agg is not None:
                if agg not in _AGGS:
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "select",
                          f'Unknown aggregation "{agg}". Allowed: {sorted(_AGGS)}.')
                    return None
                if spec is not None and not is_measure:
                    v.add(ErrorCode.COMPACT_UNSUPPORTED, "select",
                          f'Aggregation applies to measures only; "{name}" is a dimension.')
                    return None

            if is_measure:
                proj = {"kind": "measure", "measure": name}
                if agg:
                    proj["agg"] = agg
                proj["as"] = f"{name}_{agg}" if agg else name
            else:
                proj = {"kind": "dimension", "field": name}
                if is_granularity:
                    proj["granularity"] = gran
                elif is_date_part:
                    proj["datePart"] = gran
                proj["as"] = name
            out.append(proj)

        if not out:
            v.add(ErrorCode.SELECT_EMPTY, "select", "select is empty.")
            return None
        return out

    # --------------------------------------------------------------- where

    def _where(self, fields, order, model, v):
        """所有字段条件按 query string 中首次出现的顺序合取。

        紧凑形式只产生「叶子的扁平 AND」—— OR、NOT、嵌套都需要规范形式。
        """
        operands = []
        provenance: dict[str, str] = {}

        for field in order:
            node = self._leaf(field, fields[field], model, v)
            if node is not None:
                operands.append((field, node))

        if not operands:
            return None, provenance

        if len(operands) == 1:
            field, node = operands[0]
            provenance["/where"] = field
            return node, provenance

        for i, (field, _) in enumerate(operands):
            provenance[f"/where/operands/{i}"] = field
        return {"type": "and", "operands": [n for _, n in operands]}, provenance

    def _leaf(self, field: str, parts: dict, model, v: Violations):
        spec = model.field(field) if model else None
        raw = parts.get("value")
        op = parts.get("op")

        if op is not None:
            if op.startswith("x:"):
                v.add(ErrorCode.COMPACT_UNSUPPORTED, f"{field}.op",
                      f'Extension operator "{op}" is only expressible in the canonical form.')
                return None
            if op not in _ALL_OPS:
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, f"{field}.op",
                      f'Unknown operator "{op}". Allowed: {sorted(_ALL_OPS)}.')
                return None

        # 无值运算符
        if op in VALUELESS_OPS:
            if raw is not None:
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                      f'Operator "{op}" takes no value, but "{field}" was given one.')
                return None
            return {"type": op, "field": field}

        if raw is None:
            v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                  f'"{field}" has a modifier but no value.')
            return None

        lo, hi, is_range = _split_range(raw)

        if is_range or op == "between":
            if is_range and not lo and not hi:
                v.add(ErrorCode.BETWEEN_BOTH_UNBOUNDED, field,
                      "Both bounds are unbounded; that is not a condition — omit the parameter.")
                return None
            node = {"type": "between", "field": field,
                    "lower": self._literal(lo, spec, field, v) if lo else None,
                    "upper": self._literal(hi, spec, field, v) if hi else None,
                    "lowerInclusive": True, "upperInclusive": False}
            return node

        values = _split_escaped(raw, ",")

        if op in _TEXT_OPS:
            node = {"type": op, "field": field, "pattern": values[0]}
            if "escape" in parts:
                node["escape"] = parts["escape"]
            node["ignoreCase"] = parts.get("ic") == "true"
            return node

        if op in _LIST_OPS or (op is None and len(values) > 1):
            return {"type": op or "in", "field": field,
                    "values": [self._literal(x, spec, field, v) for x in values]}

        return {"type": op or "eq", "field": field,
                "value": self._literal(values[0], spec, field, v)}

    def _literal(self, raw: str, spec, field: str, v: Violations):
        """类型由 schema 决定，绝不从字面量猜。"""
        if spec is None:
            # 字段不在模型里 —— 交给校验器报 FIELD_NOT_FOUND，这里给个占位。
            return {"t": "string", "v": raw}

        t = spec.type
        if t is ValueType.INT:
            if not _INT_RE.match(raw):
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                      f'Field "{field}" is int, but "{raw}" is not an integer.')
                return {"t": "int", "v": 0}
            return {"t": "int", "v": int(raw)}
        if t is ValueType.DECIMAL:
            if not _DECIMAL_RE.match(raw):
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                      f'Field "{field}" is decimal, but "{raw}" is not a number.')
                return {"t": "decimal", "v": "0"}
            return {"t": "decimal", "v": raw}
        if t is ValueType.BOOL:
            if raw not in ("true", "false"):
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, field,
                      f'Field "{field}" is bool, but "{raw}" is neither true nor false.')
                return {"t": "bool", "v": False}
            return {"t": "bool", "v": raw == "true"}
        return {"t": t.value, "v": raw}

    # ------------------------------------------------------- orderBy / page

    def _order_by(self, raw: str | None, v: Violations):
        if not raw:
            return []
        out = []
        for item in _split_escaped(raw, ","):
            parts = item.split(":")
            entry = {"ref": parts[0]}
            if len(parts) > 1:
                if parts[1] not in _DIRECTIONS:
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "orderBy",
                          f'Unknown sort direction "{parts[1]}". Allowed: {sorted(_DIRECTIONS)}.')
                    return []
                entry["direction"] = parts[1]
            if len(parts) > 2:
                if parts[2] not in _NULLS:
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "orderBy",
                          f'Unknown nulls position "{parts[2]}". Allowed: {sorted(_NULLS)}.')
                    return []
                entry["nulls"] = parts[2]
            if len(parts) > 3:
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "orderBy",
                      f'Too many qualifiers in "{item}"; expected ref[:direction[:nulls]].')
                return []
            out.append(entry)
        return out

    def _page(self, reserved, v: Violations):
        page = {}
        if "limit" in reserved:
            n = _int_or_none(reserved["limit"])
            if n is None:
                v.add(ErrorCode.COMPACT_SYNTAX_ERROR, "limit",
                      f'limit must be an integer, got "{reserved["limit"]}".')
            else:
                page["limit"] = n
        if reserved.get("cursor"):
            page["cursor"] = reserved["cursor"]
        return page

    def _options(self, reserved, v: Violations):
        opts = {}
        for key in ("waitMs", "timeoutMs", "maxBytesScanned"):
            if key in reserved:
                n = _int_or_none(reserved[key])
                if n is None:
                    v.add(ErrorCode.COMPACT_SYNTAX_ERROR, key,
                          f'{key} must be an integer, got "{reserved[key]}".')
                else:
                    opts[key] = n
        return opts


# --------------------------------------------------------------------- helper


def _translate(pointer: str, provenance: dict[str, str]) -> str:
    """把规范形式的 JSON Pointer 翻译回用户实际写的紧凑参数名。

    这是紧凑绑定能给出好报错的关键：用户写的是 ``mobile.op=like``，
    报错就该指向 ``mobile.op``，而不是脱糖后的 ``/where/type``。
    """
    if pointer in _STATIC_TARGETS:
        return _STATIC_TARGETS[pointer]
    for prefix, param in sorted(provenance.items(), key=lambda kv: -len(kv[0])):
        if pointer == prefix or pointer.startswith(prefix + "/"):
            suffix = pointer[len(prefix):]
            if suffix == "/type":
                return f"{param}.op"
            if suffix == "/escape":
                return f"{param}.escape"
            return param
    for prefix, param in _STATIC_TARGETS.items():
        if pointer.startswith(prefix + "/"):
            return param
    if pointer.startswith("/select"):
        return "select"
    if pointer.startswith("/orderBy"):
        return "orderBy"
    return pointer


def _split_escaped(s: str, sep: str) -> list[str]:
    """按分隔符切分，反斜杠转义的分隔符不参与切分。"""
    out, cur, i = [], [], 0
    while i < len(s):
        if s[i] == "\\" and i + 1 < len(s):
            cur.append(s[i + 1])
            i += 2
            continue
        if s.startswith(sep, i):
            out.append("".join(cur))
            cur = []
            i += len(sep)
            continue
        cur.append(s[i])
        i += 1
    out.append("".join(cur))
    return out


def _split_range(s: str):
    """检测未转义的 ``..``。返回 (lower, upper, 是否区间)。"""
    i = 0
    while i < len(s):
        if s[i] == "\\":
            i += 2
            continue
        if s.startswith("..", i):
            return _unescape(s[:i]), _unescape(s[i + 2:]), True
        i += 1
    return None, None, False


def _unescape(s: str) -> str:
    out, i = [], 0
    while i < len(s):
        if s[i] == "\\" and i + 1 < len(s):
            out.append(s[i + 1])
            i += 2
            continue
        out.append(s[i])
        i += 1
    return "".join(out)


def _int_or_none(s: str):
    try:
        return int(s)
    except (TypeError, ValueError):
        return None
