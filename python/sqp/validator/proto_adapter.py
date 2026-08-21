"""protobuf 绑定适配器。

把 pb 消息转成与规范形式 JSON **完全相同**的那棵 AST，于是两种绑定
共用同一个校验器 —— 这正是协议 §01「两种绑定，一个语义模型」在代码层的落地。

两处判别机制的差异值得留意：

* JSON 绑定用显式的 ``{"t": 类型, "v": 值}`` 标签，因为 JSON 没有原生判别式联合。
* protobuf 绑定用 ``oneof`` 的 case 作判别式，不再重复一个 type 字段 ——
  重复会制造「标签与实际值不一致」的非法状态。

同一语义模型，各用各自最自然的判别机制。
"""

from __future__ import annotations

from sqp.v1 import common_pb2, predicate_pb2, query_pb2

from .ast import (
    Agg, And, Between, BoundValue, Comparison, DimensionProjection, Extension,
    InList, Literal, MeasureProjection, Not, NullCheck, Or, OrderBy, Page,
    Query, QueryOptions, RequestContext, Scope, TextMatch, Unbounded, ValueType,
)
from .errors import ROOT, ErrorCode, Violations, ptr, ptr_idx

_COMPARE_OP = {
    predicate_pb2.COMPARE_OP_EQ: "eq",
    predicate_pb2.COMPARE_OP_NE: "ne",
    predicate_pb2.COMPARE_OP_GT: "gt",
    predicate_pb2.COMPARE_OP_GTE: "gte",
    predicate_pb2.COMPARE_OP_LT: "lt",
    predicate_pb2.COMPARE_OP_LTE: "lte",
}

_TEXT_OP = {
    predicate_pb2.TEXT_OP_LIKE: "like",
    predicate_pb2.TEXT_OP_STARTS_WITH: "startsWith",
    predicate_pb2.TEXT_OP_ENDS_WITH: "endsWith",
}

_AGG = {
    common_pb2.AGG_SUM: Agg.SUM,
    common_pb2.AGG_AVG: Agg.AVG,
    common_pb2.AGG_MIN: Agg.MIN,
    common_pb2.AGG_MAX: Agg.MAX,
    common_pb2.AGG_COUNT: Agg.COUNT,
    common_pb2.AGG_COUNT_DISTINCT: Agg.COUNT_DISTINCT,
}

_GRANULARITY = {
    common_pb2.GRANULARITY_HOUR: "hour",
    common_pb2.GRANULARITY_DAY: "day",
    common_pb2.GRANULARITY_WEEK: "week",
    common_pb2.GRANULARITY_MONTH: "month",
    common_pb2.GRANULARITY_QUARTER: "quarter",
    common_pb2.GRANULARITY_YEAR: "year",
}

#: 时间抽取。刻意没有 WEEK_OF_YEAR —— 见 common.proto 里的说明。
_DATE_PART = {
    common_pb2.DATE_PART_HOUR_OF_DAY: "hourOfDay",
    common_pb2.DATE_PART_DAY_OF_WEEK: "dayOfWeek",
    common_pb2.DATE_PART_DAY_OF_MONTH: "dayOfMonth",
    common_pb2.DATE_PART_DAY_OF_YEAR: "dayOfYear",
    common_pb2.DATE_PART_MONTH_OF_YEAR: "monthOfYear",
    common_pb2.DATE_PART_QUARTER_OF_YEAR: "quarterOfYear",
}

#: 时间序列缺口补齐。此前 proto_adapter 【压根没读 fill】——
#: DimensionProjection 里两个字段都写死 None，于是 gRPC 调用方传的 fill
#: 在进校验器之前就没了：既不会补齐，也不会报 CAPABILITY_NOT_SUPPORTED。
_FILL_MODE = {
    query_pb2.FILL_MODE_ZERO: "zero",
    query_pb2.FILL_MODE_NULL: "null",
    query_pb2.FILL_MODE_PREVIOUS: "previous",
}

_FILL_RANGE = {
    query_pb2.FILL_RANGE_QUERY_BOUNDS: "queryBounds",
    query_pb2.FILL_RANGE_DATA_BOUNDS: "dataBounds",
}

_SORT = {
    common_pb2.SORT_DIRECTION_ASC: "asc",
    common_pb2.SORT_DIRECTION_DESC: "desc",
}

_NULLS = {
    common_pb2.NULL_ORDER_FIRST: "first",
    common_pb2.NULL_ORDER_LAST: "last",
}


def literal_from_pb(pb: common_pb2.Literal) -> Literal | None:
    """oneof 的 case 即类型判别式，无需额外的 type 字段。"""
    which = pb.WhichOneof("value")
    if which is None:
        return None
    match which:
        case "string_value":
            return Literal(ValueType.STRING, pb.string_value)
        case "int_value":
            return Literal(ValueType.INT, pb.int_value)
        case "decimal_value":
            return Literal(ValueType.DECIMAL, pb.decimal_value)
        case "bool_value":
            return Literal(ValueType.BOOL, pb.bool_value)
        case "date_value":
            return Literal(ValueType.DATE, pb.date_value)
        case "timestamp_value":
            return Literal(ValueType.TIMESTAMP, pb.timestamp_value)
        case "null_value":
            return Literal(ValueType.NULL, None)
        case "relative_value":
            r = pb.relative_value
            return Literal(ValueType.RELATIVE, r.expr,
                           anchor=r.anchor or None, tz=r.tz or None)
    return None


def predicate_from_pb(pb: predicate_pb2.Predicate, v: Violations, p: str = ""):
    node = pb.WhichOneof("node")
    if node is None:
        v.add(ErrorCode.PREDICATE_TYPE_MISSING, ptr(p, "type"), "Predicate has no node set.")
        return None

    match node:
        case "and" | "or":
            inner = getattr(pb, node)
            base = ptr(p, "operands")
            ops = []
            for i, child in enumerate(inner.operands):
                c = predicate_from_pb(child, v, ptr_idx(base, i))
                if c is not None:
                    ops.append(c)
            return And(tuple(ops)) if node == "and" else Or(tuple(ops))

        case "not":
            if not pb.not_.HasField("operand"):
                v.add(ErrorCode.NOT_MISSING_OPERAND, ptr(p, "operand"), '"not" requires an operand.')
                return None
            inner = predicate_from_pb(pb.not_.operand, v, ptr(p, "operand"))
            return None if inner is None else Not(inner)

        case "comparison":
            c = pb.comparison
            lit = literal_from_pb(c.value)
            if lit is None:
                v.add(ErrorCode.LITERAL_MALFORMED, ptr(p, "value"), "Comparison value is unset.")
                return None
            return Comparison(c.field, _COMPARE_OP.get(c.op, ""), lit)

        case "in_list":
            il = pb.in_list
            vals = [x for x in (literal_from_pb(l) for l in il.values) if x is not None]
            return InList(il.field, il.negated, tuple(vals))

        case "between":
            b = pb.between
            # protobuf 的 presence 语义天然区分了「键缺失」与「显式无界」，
            # 与 JSON 绑定中 `"upper" in node` 和 `node["upper"] is None` 的区分一致。
            if not b.HasField("lower"):
                v.add(ErrorCode.BETWEEN_BOUND_MISSING, ptr(p, "lower"),
                      '"between" requires a lower bound; set unbounded=true to declare it unbounded.')
            if not b.HasField("upper"):
                v.add(ErrorCode.BETWEEN_BOUND_MISSING, ptr(p, "upper"),
                      '"between" requires an upper bound; set unbounded=true to declare it unbounded.')
            if not (b.HasField("lower") and b.HasField("upper")):
                return None
            lo = _bound_from_pb(b.lower)
            up = _bound_from_pb(b.upper)
            if lo is None or up is None:
                v.add(ErrorCode.LITERAL_MALFORMED, p, "Between bound is malformed.")
                return None
            return Between(b.field, lo, up, b.lower_inclusive, b.upper_inclusive)

        case "null_check":
            nc = pb.null_check
            return NullCheck(nc.field, nc.negated)

        case "text_match":
            t = pb.text_match
            return TextMatch(t.field, _TEXT_OP.get(t.op, ""), t.pattern,
                             t.escape or None, t.ignore_case)

        case "extension":
            e = pb.extension
            args = [x for x in (literal_from_pb(a) for a in e.args) if x is not None]
            return Extension(e.field, e.op, tuple(args))

    return None


def _bound_from_pb(pb: predicate_pb2.Bound):
    which = pb.WhichOneof("bound")
    if which == "unbounded":
        return Unbounded() if pb.unbounded else None
    if which == "value":
        lit = literal_from_pb(pb.value)
        return None if lit is None else BoundValue(lit)
    return None


def query_from_pb(pb: query_pb2.Query, v: Violations) -> Query:
    select = []
    base = ptr(ROOT, "select")
    for i, proj in enumerate(pb.select):
        pp = ptr_idx(base, i)
        kind = proj.WhichOneof("kind")
        if kind == "dimension":
            d = proj.dimension
            select.append(DimensionProjection(
                field=d.field,
                alias=proj.alias or d.field,
                granularity=_GRANULARITY.get(d.granularity),
                fill_mode=(_FILL_MODE.get(d.fill.mode) if d.HasField("fill") else None),
                fill_range=(_FILL_RANGE.get(d.fill.range, "queryBounds")
                            if d.HasField("fill") else None),
                date_part=_DATE_PART.get(d.date_part),
            ))
        elif kind == "measure":
            m = proj.measure
            where = predicate_from_pb(m.where, v, ptr(pp, "where")) if m.HasField("where") else None
            select.append(MeasureProjection(
                measure=m.measure,
                alias=proj.alias or m.measure,
                agg=_AGG.get(m.agg),
                where=where,
                compare_offset=m.compare.offset if m.HasField("compare") else None,
                compare_output=None,
                scope=Scope.ALL if m.scope == query_pb2.SCOPE_ALL else Scope.PAGE,
            ))
        else:
            v.add(ErrorCode.PROJECTION_KIND_MISSING, ptr(pp, "kind"), "Projection has no kind set.")

    where = predicate_from_pb(pb.where, v, ptr(ROOT, "where")) if pb.HasField("where") else None

    order_by = tuple(
        OrderBy(o.ref, _SORT.get(o.dir, "asc"), _NULLS.get(o.nulls))
        for o in pb.order_by
    )

    page = Page(pb.page.limit, pb.page.cursor or None) if pb.HasField("page") else Page()

    context = None
    if pb.HasField("context"):
        c = pb.context
        context = RequestContext(c.tenant or None, c.actor or None, c.purpose or None)

    options = QueryOptions()
    if pb.HasField("options"):
        o = pb.options
        options = QueryOptions(o.wait_ms, o.timeout_ms, o.max_bytes_scanned)

    return Query(pb.model, tuple(select), where, order_by, page, context, options)
