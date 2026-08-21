"""规范形式（Canonical JSON）读取器。

只负责「能不能构造出结构合法的 AST」；字段是否存在、运算符是否被允许
这类需要模型元数据的判断，属于 :mod:`sqp.validator.core`。

严格模式：未知字段必须报错。拼错一个字段名而被静默忽略，意味着某个
过滤条件根本没生效，而结果看上去完全正常 —— 这在分析接口上比直接报错
危险得多。宽进严出在这里不适用。
"""

from __future__ import annotations

import re
import zoneinfo

from .ast import (
    Agg, And, Between, BoundValue, Comparison, DimensionProjection, Extension,
    InList, Literal, MeasureProjection, Not, NullCheck, Or, OrderBy, Page,
    HintValue, Query, QueryOptions, RequestContext, Scope, TextMatch, Unbounded,
    ValueType,
)
from .errors import ROOT, ErrorCode, Violations, ptr, ptr_idx

K_QUERY = {"model", "select", "where", "orderBy", "page", "context", "options"}
K_DIM = {"kind", "field", "granularity", "datePart", "fill", "as"}
K_MEA = {"kind", "measure", "agg", "where", "compare", "scope", "as"}
K_ORDER = {"ref", "direction", "nulls"}
K_PAGE = {"limit", "cursor"}
K_CTX = {"tenant", "actor", "purpose"}
K_OPTS = {"waitMs", "timeoutMs", "maxBytesScanned", "hints"}
K_LIT = {"t", "v", "anchor", "tz"}
K_FILL = {"mode", "range"}
K_CMP = {"offset", "forward", "output"}
K_LOGIC = {"type", "operands"}
K_NOT = {"type", "operand"}
K_COMPARE = {"type", "field", "value"}
K_INLIST = {"type", "field", "values"}
K_BETWEEN = {"type", "field", "lower", "upper", "lowerInclusive", "upperInclusive"}
K_NULLCK = {"type", "field"}
K_TEXT = {"type", "field", "pattern", "escape", "ignoreCase"}
K_EXT = {"type", "field", "args"}

#: ISO-8601 duration，允许前导负号（例如 -P7D）。
_DURATION = re.compile(
    r"^-?P(?!$)(\d+Y)?(\d+M)?(\d+W)?(\d+D)?(T(?!$)(\d+H)?(\d+M)?(\d+(\.\d+)?S)?)?$")

#: 相对时间锚点。封闭集合 —— 锚点决定了「相对于什么」，含糊不得。
_ANCHORS = frozenset({"now", "today", "weekStart", "monthStart", "quarterStart", "yearStart"})

#: 枚举字段的封闭取值。键存在但取值未定义时报 ENUM_VALUE_UNKNOWN，绝不静默丢弃。
_ENUMS = {
    "granularity":  frozenset({"hour", "day", "week", "month", "quarter", "year"}),
    # 刻意不含 weekOfYear：ISO 周恒以周一为界，与模型级 weekStart 冲突；
    # 且不配 isoYear 就是陷阱（2027-01-01 属于 2026 年的第 53 周）。
    "datePart":     frozenset({"hourOfDay", "dayOfWeek", "dayOfMonth", "dayOfYear",
                               "monthOfYear", "quarterOfYear"}),
    "agg":          frozenset({"sum", "avg", "min", "max", "count", "countDistinct"}),
    "scope":        frozenset({"page", "all"}),
    "direction":    frozenset({"asc", "desc"}),
    "nulls":        frozenset({"first", "last"}),
    "mode":         frozenset({"zero", "null", "previous"}),
    # fill.range。此前它是自由字符串，取值只写在 proto 的注释里
    # （// "queryBounds" | "dataBounds"）而无人执行 —— 「未知枚举值不得静默丢弃」
    # 这条不变量漏掉了它，因为它在类型上不是 enum 而是 string
    "range":        frozenset({"queryBounds", "dataBounds"}),
    "output":       frozenset({"value", "delta", "ratio"}),
}

_COMPARE_OPS = {"eq", "ne", "gt", "gte", "lt", "lte"}
_TEXT_OPS = {"like", "startsWith", "endsWith"}


class QueryReader:
    __slots__ = ("v",)

    def __init__(self, violations: Violations) -> None:
        self.v = violations

    # -------------------------------------------------------------- query

    def read(self, root: object) -> Query | None:
        if not isinstance(root, dict):
            self.v.add(ErrorCode.UNKNOWN_FIELD, ROOT, "Request body must be a JSON object.")
            return None
        self._strict(root, ROOT, K_QUERY)

        model = _s(root, "model", "")

        select = []
        sel = root.get("select")
        if isinstance(sel, list):
            base = ptr(ROOT, "select")
            for i, item in enumerate(sel):
                p = self._projection(item, ptr_idx(base, i))
                if p is not None:
                    select.append(p)

        where = None
        if "where" in root and root["where"] is not None:
            where = self._predicate(root["where"], ptr(ROOT, "where"))

        order_by = []
        ob = root.get("orderBy")
        if isinstance(ob, list):
            base = ptr(ROOT, "orderBy")
            for i, item in enumerate(ob):
                o = self._order_by(item, ptr_idx(base, i))
                if o is not None:
                    order_by.append(o)

        page = Page()
        if isinstance(root.get("page"), dict):
            pnode = root["page"]
            self._strict(pnode, ptr(ROOT, "page"), K_PAGE)
            page = Page(limit=_i(pnode, "limit", 0), cursor=_s(pnode, "cursor", None))

        context = None
        if isinstance(root.get("context"), dict):
            c = root["context"]
            self._strict(c, ptr(ROOT, "context"), K_CTX)
            context = RequestContext(_s(c, "tenant", None), _s(c, "actor", None), _s(c, "purpose", None))

        options = QueryOptions()
        if isinstance(root.get("options"), dict):
            o = root["options"]
            self._strict(o, ptr(ROOT, "options"), K_OPTS)
            hints = []
            hn = o.get("hints")
            if isinstance(hn, dict):
                hp = ptr(ptr(ROOT, "options"), "hints")
                for k, val in hn.items():
                    if isinstance(val, bool):
                        hints.append((k, HintValue("bool", val)))
                    elif isinstance(val, int):
                        hints.append((k, HintValue("int", val)))
                    elif isinstance(val, str):
                        hints.append((k, HintValue("string", val)))
                    else:
                        self.v.add(ErrorCode.HINT_TYPE_MISMATCH, ptr(hp, k),
                                   "Hint value must be an integer, boolean or string.")
            options = QueryOptions(_i(o, "waitMs", 0), _i(o, "timeoutMs", 0),
                                   _i(o, "maxBytesScanned", 0), tuple(hints))

        return Query(model, tuple(select), where, tuple(order_by), page, context, options)

    # --------------------------------------------------------- projection

    def _projection(self, n: object, p: str):
        if not isinstance(n, dict):
            self.v.add(ErrorCode.PROJECTION_KIND_MISSING, ptr(p, "kind"), "Projection must be an object.")
            return None

        kind = _s(n, "kind", None)
        if kind == "dimension":
            self._strict(n, p, K_DIM)
            fld = _s(n, "field", "")
            gran = self._enum(n, "granularity", p)
            part = self._enum(n, "datePart", p)
            fill = n.get("fill")
            fm = fr = None
            if isinstance(fill, dict):
                self._strict(fill, ptr(p, "fill"), K_FILL)
                fm = self._enum(fill, "mode", ptr(p, "fill"))
                # 未知取值报 ENUM_VALUE_UNKNOWN，绝不静默当成默认值。
                # 键缺失才落到 queryBounds
                fr = (self._enum(fill, "range", ptr(p, "fill"))
                      if "range" in fill else "queryBounds")
            return DimensionProjection(fld, _s(n, "as", fld), gran, fm, fr,
                                       date_part=part)

        if kind == "measure":
            self._strict(n, p, K_MEA)
            measure = _s(n, "measure", "")
            where = None
            if "where" in n and n["where"] is not None:
                where = self._predicate(n["where"], ptr(p, "where"))
            offset = output = None
            cmp_node = n.get("compare")
            if isinstance(cmp_node, dict):
                cp = ptr(p, "compare")
                self._strict(cmp_node, cp, K_CMP)
                output = self._enum(cmp_node, "output", cp)
                offset = _s(cmp_node, "offset", None)
                if offset is not None and not _DURATION.match(offset):
                    self.v.add(ErrorCode.DURATION_MALFORMED, ptr(cp, "offset"),
                               'compare.offset must be an ISO-8601 duration (e.g. "P1Y"), '
                               f'got "{offset}".')
                    offset = None
            agg_raw = self._enum(n, "agg", p)
            scope_raw = self._enum(n, "scope", p)
            return MeasureProjection(
                measure=measure,
                alias=_s(n, "as", measure),
                agg=Agg(agg_raw) if agg_raw else None,
                where=where,
                compare_offset=offset,
                compare_output=output,
                scope=Scope(scope_raw) if scope_raw else Scope.PAGE,
            )

        self.v.add(ErrorCode.PROJECTION_KIND_MISSING, ptr(p, "kind"),
                   'Projection kind must be "dimension" or "measure".')
        return None

    def _order_by(self, n: object, p: str):
        if not isinstance(n, dict):
            return None
        self._strict(n, p, K_ORDER)
        direction = self._enum(n, "direction", p)
        nulls = self._enum(n, "nulls", p)
        return OrderBy(_s(n, "ref", ""), direction or "asc", nulls)

    # ---------------------------------------------------------- predicate

    def _predicate(self, n: object, p: str):
        if not isinstance(n, dict):
            self.v.add(ErrorCode.PREDICATE_TYPE_MISSING, ptr(p, "type"),
                       'Predicate must be an object with a "type".')
            return None

        t = n.get("type")
        if not isinstance(t, str) or not t.strip():
            self.v.add(ErrorCode.PREDICATE_TYPE_MISSING, ptr(p, "type"),
                       'Predicate is missing required "type".')
            return None

        if t in ("and", "or"):
            self._strict(n, p, K_LOGIC)
            ops = []
            arr = n.get("operands")
            if isinstance(arr, list):
                base = ptr(p, "operands")
                for i, child in enumerate(arr):
                    c = self._predicate(child, ptr_idx(base, i))
                    if c is not None:
                        ops.append(c)
            # operands 为空是 **有定义** 的：and 恒真，or 恒假。
            return And(tuple(ops)) if t == "and" else Or(tuple(ops))

        if t == "not":
            self._strict(n, p, K_NOT)
            if n.get("operand") is None:
                self.v.add(ErrorCode.NOT_MISSING_OPERAND, ptr(p, "operand"), '"not" requires an operand.')
                return None
            inner = self._predicate(n["operand"], ptr(p, "operand"))
            return None if inner is None else Not(inner)

        if t in _COMPARE_OPS:
            self._strict(n, p, K_COMPARE)
            lit = self._literal(n.get("value"), ptr(p, "value"))
            return None if lit is None else Comparison(_s(n, "field", ""), t, lit)

        if t in ("in", "notIn"):
            self._strict(n, p, K_INLIST)
            vals = []
            arr = n.get("values")
            if isinstance(arr, list):
                base = ptr(p, "values")
                for i, item in enumerate(arr):
                    l = self._literal(item, ptr_idx(base, i))
                    if l is not None:
                        vals.append(l)
            return InList(_s(n, "field", ""), t == "notIn", tuple(vals))

        if t == "between":
            self._strict(n, p, K_BETWEEN)
            # 关键区分：键缺失 => 错误（可能是忘了传）；键存在而值为 null => 显式无界。
            has_lower, has_upper = "lower" in n, "upper" in n
            if not has_lower:
                self.v.add(ErrorCode.BETWEEN_BOUND_MISSING, ptr(p, "lower"),
                           '"between" requires a "lower" key; use null to declare it unbounded.')
            if not has_upper:
                self.v.add(ErrorCode.BETWEEN_BOUND_MISSING, ptr(p, "upper"),
                           '"between" requires an "upper" key; use null to declare it unbounded.')
            if not (has_lower and has_upper):
                return None
            lo = self._bound(n["lower"], ptr(p, "lower"))
            up = self._bound(n["upper"], ptr(p, "upper"))
            if lo is None or up is None:
                return None
            return Between(_s(n, "field", ""), lo, up,
                           _b(n, "lowerInclusive", True), _b(n, "upperInclusive", False))

        if t in ("isNull", "isNotNull"):
            self._strict(n, p, K_NULLCK)
            return NullCheck(_s(n, "field", ""), t == "isNotNull")

        if t in _TEXT_OPS:
            self._strict(n, p, K_TEXT)
            return TextMatch(_s(n, "field", ""), t, _s(n, "pattern", ""),
                             _s(n, "escape", None), _b(n, "ignoreCase", False))

        if t.startswith("x:"):
            self._strict(n, p, K_EXT)
            args = []
            arr = n.get("args")
            if isinstance(arr, list):
                base = ptr(p, "args")
                for i, item in enumerate(arr):
                    l = self._literal(item, ptr_idx(base, i))
                    if l is not None:
                        args.append(l)
            return Extension(_s(n, "field", ""), t, tuple(args))

        self.v.add(ErrorCode.PREDICATE_TYPE_UNKNOWN, ptr(p, "type"),
                   f'Unknown predicate type "{t}". Extension operators must use the "x:" namespace.')
        return None

    def _bound(self, n: object, p: str):
        if n is None:
            return Unbounded()
        lit = self._literal(n, p)
        return None if lit is None else BoundValue(lit)

    # ------------------------------------------------------------ literal

    def _literal(self, n: object, p: str) -> Literal | None:
        if not isinstance(n, dict):
            self.v.add(ErrorCode.LITERAL_MALFORMED, p,
                       'Literal must be an object of the form {"t":..,"v":..}.')
            return None
        self._strict(n, p, K_LIT)

        raw_t = _s(n, "t", None)
        if raw_t not in ValueType._value2member_map_:
            self.v.add(ErrorCode.LITERAL_MALFORMED, ptr(p, "t"),
                       'Literal is missing a known type tag "t".')
            return None
        vt = ValueType(raw_t)
        if vt is ValueType.NULL:
            return Literal(ValueType.NULL, None)

        if n.get("v") is None:
            self.v.add(ErrorCode.LITERAL_MALFORMED, ptr(p, "v"),
                       f'Literal of type "{vt.value}" requires a value; use {{"t":"null"}} for null.')
            return None

        v = n["v"]
        if vt is ValueType.RELATIVE:
            return self._relative(n, str(v), p)
        return Literal(vt, v)

    def _relative(self, n: dict, expr: str, p: str) -> Literal | None:
        """相对时间字面量。三项都校验：duration 格式、锚点、时区。

        时区库由平台提供（Python 用 zoneinfo）。冷门时区在不同运行时之间
        可能有出入 —— 这是已知的跨实现一致性边界，见 docs/semantics.md。
        """
        ok = True
        if not _DURATION.match(expr):
            self.v.add(ErrorCode.DURATION_MALFORMED, ptr(p, "v"),
                       'Relative time must be an ISO-8601 duration (e.g. "-P7D"), '
                       f'got "{expr}".')
            ok = False
        anchor = _s(n, "anchor", None)
        if anchor is not None and anchor not in _ANCHORS:
            self.v.add(ErrorCode.ANCHOR_UNKNOWN, ptr(p, "anchor"),
                       f'Unknown anchor "{anchor}". Allowed: {sorted(_ANCHORS)}.')
            ok = False
        tz = _s(n, "tz", None)
        if tz is not None and tz not in zoneinfo.available_timezones():
            self.v.add(ErrorCode.TIMEZONE_UNKNOWN, ptr(p, "tz"),
                       f'Unknown IANA timezone "{tz}".')
            ok = False
        return Literal(ValueType.RELATIVE, expr, anchor=anchor, tz=tz) if ok else None

    # ------------------------------------------------------------- helper

    def _enum(self, n: dict, field: str, p: str):
        """读取枚举字段。

        键缺失 → 返回 None（走默认值）；键存在但取值未定义 → 报
        ``ENUM_VALUE_UNKNOWN``。

        这一层不能省：静默丢弃未知枚举值，意味着查询会悄悄换一种语义执行 ——
        ``granularity: "fortnight"`` 被丢掉后按原始粒度分组，结果行数完全不同，
        但看上去毫无异常。
        """
        raw = _s(n, field, None)
        if raw is None:
            return None
        if raw not in _ENUMS[field]:
            self.v.add(ErrorCode.ENUM_VALUE_UNKNOWN, ptr(p, field),
                       f'Unknown value "{raw}" for "{field}". '
                       f'Allowed: {sorted(_ENUMS[field])}.')
            return None
        return raw

    def _strict(self, n: dict, p: str, allowed: set[str]) -> None:
        """严格模式：未知键一律报错，绝不静默忽略。"""
        for key in n:
            if key not in allowed:
                self.v.add(ErrorCode.UNKNOWN_FIELD, ptr(p, key),
                           f'Unknown field "{key}". Allowed here: {sorted(allowed)}.')


def _s(n: dict, f: str, default):
    v = n.get(f)
    if v is None or isinstance(v, (dict, list)):
        return default
    return str(v)


def _i(n: dict, f: str, default: int) -> int:
    v = n.get(f)
    return v if isinstance(v, int) and not isinstance(v, bool) else default


def _b(n: dict, f: str, default: bool) -> bool:
    v = n.get(f)
    return v if isinstance(v, bool) else default
