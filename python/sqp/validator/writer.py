"""``Query`` → 规范形式 JSON。``reader.py`` 的反向。

与 Java 侧 ``dev.sqp.json.QueryWriter`` **逐条对应**，而且要求比「结构相同」更强：
两边序列化出来的字符串必须**逐字节相同**。指纹算的就是那个串。

「规范」不是「随便一种能读回来的写法」，是**确定性的**：

* **键序固定**，与 ``schema/query.schema.json`` 的声明顺序一致
* **可省的就省** —— 空的 orderBy / page / options 不出现；但语义上可选、
  值上有意义的一律写出来（``ignoreCase``、``lowerInclusive``），因为
  「没写」和「写了 false」在协议里同义，而指纹不能依赖调用方写没写
* **hints 按名字排序** —— 迭代顺序不该泄漏成指纹的一部分
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import replace

from .ast import (
    And, Between, BoundValue, Comparison, DimensionProjection, Extension, InList,
    Literal, MeasureProjection, Not, NullCheck, Or, Query, QueryOptions, Scope,
    TextMatch, Unbounded, ValueType,
)


def write(q: Query) -> dict:
    """规范形式的 dict。键的插入顺序即规范键序。"""
    out: dict = {"model": q.model, "select": [_projection(p) for p in q.select]}

    if q.where is not None:
        out["where"] = _predicate(q.where)

    if q.order_by:
        out["orderBy"] = [_order_by(o) for o in q.order_by]

    if q.page is not None and (q.page.limit > 0 or q.page.cursor is not None):
        page: dict = {}
        if q.page.limit > 0:
            page["limit"] = q.page.limit
        if q.page.cursor is not None:
            page["cursor"] = q.page.cursor
        out["page"] = page

    if q.context is not None:
        out["context"] = {"tenant": q.context.tenant, "actor": q.context.actor,
                          "purpose": q.context.purpose}

    o = q.options
    if o is not None and (o.wait_ms or o.timeout_ms or o.max_bytes_scanned or o.hints):
        options: dict = {}
        if o.wait_ms:
            options["waitMs"] = o.wait_ms
        if o.timeout_ms:
            options["timeoutMs"] = o.timeout_ms
        if o.max_bytes_scanned:
            options["maxBytesScanned"] = o.max_bytes_scanned
        if o.hints:
            # 按名字排序：Map 的迭代顺序不该泄漏成指纹的一部分
            options["hints"] = {name: hv.value for name, hv in sorted(o.hints)}
        out["options"] = options

    return out


def canonical_string(q: Query) -> str:
    """确定性紧凑序列化 —— 指纹算的就是这个串。

    ``separators`` 与 ``ensure_ascii=False`` 是为了与 Jackson 的
    ``ObjectNode.toString()`` 逐字节对齐：无空格、非 ASCII 不转义。
    """
    return json.dumps(write(q), ensure_ascii=False, separators=(",", ":"))


def query_hash(q: Query) -> str:
    """规范形式的确定性指纹。与 Java 侧 ``ValidatingQueryService.queryHash`` 同值。

    **只覆盖语义段**：context 与 options 不参与指纹，因为它们不改变结果。
    做法是把这两段置空后交给 writer —— writer 本来就会省略空的段，
    于是「哪些参与指纹」由一处决定，不用维护第二套序列化。

    这个值是拿来做**结果缓存与幂等键**的，所以它必须跨实现相同。此前不是：
    Java 侧算的是 record 的 ``toString()`` 拼接，Python 侧（``server.py``）
    算的是 protobuf 字节，两边永远对不上，而字段名都叫 ``query_hash``。
    """
    semantic = replace(q, context=None, options=QueryOptions())
    digest = hashlib.sha256(canonical_string(semantic).encode("utf-8")).hexdigest()
    return f"sha256:{digest[:16]}"


# ------------------------------------------------------------------------ 投影


def _projection(p) -> dict:
    if isinstance(p, DimensionProjection):
        n: dict = {"kind": "dimension", "field": p.field}
        if p.granularity is not None:
            n["granularity"] = p.granularity
        if p.date_part is not None:
            n["datePart"] = p.date_part
        if p.fill_mode is not None or p.fill_range is not None:
            fill: dict = {}
            if p.fill_mode is not None:
                fill["mode"] = p.fill_mode
            if p.fill_range is not None:
                fill["range"] = p.fill_range
            n["fill"] = fill
        n["as"] = p.alias
        return n

    assert isinstance(p, MeasureProjection)
    n = {"kind": "measure", "measure": p.measure}
    if p.agg is not None:
        n["agg"] = p.agg.value
    if p.where is not None:
        n["where"] = _predicate(p.where)
    if p.compare_offset is not None or p.compare_output is not None:
        cmp_: dict = {}
        if p.compare_offset is not None:
            cmp_["offset"] = p.compare_offset
        if p.compare_output is not None:
            cmp_["output"] = p.compare_output
        n["compare"] = cmp_
    if p.scope is not None and p.scope is not Scope.PAGE:
        n["scope"] = p.scope.value
    n["as"] = p.alias
    return n


def _order_by(o) -> dict:
    n: dict = {"ref": o.ref}
    if o.direction is not None:
        n["direction"] = o.direction
    if o.nulls is not None:
        n["nulls"] = o.nulls
    return n


# ------------------------------------------------------------------------ 谓词


def _predicate(p) -> dict:
    if isinstance(p, And):
        return {"type": "and", "operands": [_predicate(c) for c in p.operands]}
    if isinstance(p, Or):
        return {"type": "or", "operands": [_predicate(c) for c in p.operands]}
    if isinstance(p, Not):
        return {"type": "not", "operand": _predicate(p.operand)}
    if isinstance(p, Comparison):
        return {"type": p.op, "field": p.field, "value": _literal(p.value)}
    if isinstance(p, InList):
        return {"type": "notIn" if p.negated else "in", "field": p.field,
                "values": [_literal(v) for v in p.values]}
    if isinstance(p, Between):
        # lower / upper 两个键**都必须写**，即使是无界 —— 协议里「键缺失」
        # 与「显式无界」是两件事，缺一个就换了个意思
        return {"type": "between", "field": p.field,
                "lower": _bound(p.lower), "upper": _bound(p.upper),
                "lowerInclusive": p.lower_inclusive,
                "upperInclusive": p.upper_inclusive}
    if isinstance(p, NullCheck):
        return {"type": "isNotNull" if p.negated else "isNull", "field": p.field}
    if isinstance(p, TextMatch):
        n: dict = {"type": p.op, "field": p.field, "pattern": p.pattern}
        if p.escape is not None:
            n["escape"] = p.escape
        n["ignoreCase"] = p.ignore_case
        return n
    assert isinstance(p, Extension)
    return {"type": p.op, "field": p.field, "args": [_literal(a) for a in p.args]}


def _bound(b):
    if isinstance(b, BoundValue):
        return _literal(b.literal)
    assert isinstance(b, Unbounded)
    # 显式无界写成 null —— 与「这个键不存在」区分开
    return None


# ---------------------------------------------------------------------- 字面量


def _literal(l: Literal) -> dict:
    n: dict = {"t": l.type.value}
    if l.type is ValueType.NULL:
        n["v"] = None
        return n
    n["v"] = l.value
    if l.type is ValueType.RELATIVE:
        if l.anchor is not None:
            n["anchor"] = l.anchor
        if l.tz is not None:
            n["tz"] = l.tz
    return n
