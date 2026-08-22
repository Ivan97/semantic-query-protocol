"""扇出规划 —— 一次查询碰到的每条关系该怎么处置。

**这份判定只有一处实现**，校验器读它；Java 侧的 SQL 生成器也读同一份逻辑的
Java 实现。与 ``groups.grouping_keys`` 同一个理由：两边各写一份，走法一旦不
一致，校验器放行的查询就会生成一段结果不对的 SQL —— 而且是**静默**不对。

三态，不是「告警还是拒绝」二选一。实测（两个引擎逐值相同，
``hotel_trade`` × ``trade_tag``，条件 ``tag IN ('business','late')``）::

    JOIN          北京 3200.00   合计 4900.00
    EXISTS 半连接  北京 2000.00   合计 3700.00

订单 001 同时有 business 与 late 两个标签，于是被数了两次。
**而 3200 看着完全合理** —— 没有任何东西提示它错了。

===========================  ================  ===========================
一对多关系的字段出现在        处置              为什么
===========================  ================  ===========================
只在顶层 AND 的谓词里          semi_joined       改写成 EXISTS，不放大
投影里（当分组键）             fanning_out       必须 join 才取得到那一列
谓词里但不在顶层 AND           fanning_out       ``A OR tag = x`` 拆不开
都不出现                       都不在集合里       join 消除
===========================  ================  ===========================

**三态把「一定错」的情形通过改写消掉了**，剩下的只是「不可加」——
结果不是*错的*，是 non-additive，所以告警就够，不必拒绝。
"""

from __future__ import annotations

from dataclasses import dataclass

from .ast import And, DimensionProjection, Not, Or, Query
from .spec import Cardinality, ModelSpec


@dataclass(frozen=True, slots=True)
class Plan:
    """:param joined: 需要真的 JOIN 的关系
    :param semi_joined: 可以改写成 EXISTS 半连接的关系（一定是 toMany）
    :param fanning_out: 会放大聚合的关系 —— joined 的子集，要发告警
    """

    joined: frozenset[str] = frozenset()
    semi_joined: frozenset[str] = frozenset()
    fanning_out: frozenset[str] = frozenset()


def plan(q: Query, model: ModelSpec) -> Plan:
    if model.physical is None or not model.physical.has_relations:
        return Plan()

    projected = _relations_of(_projected_fields(q), model)
    in_top_level_and = _relations_of(_fields_in(_conjuncts(q.where)), model)
    in_any = _relations_of(_fields_in([q.where] if q.where is not None else []), model)

    joined: set[str] = set()
    semi: set[str] = set()
    fanning: set[str] = set()

    for r in model.physical.relations:
        if r.name not in projected and r.name not in in_any:
            continue                                     # join 消除
        if r.cardinality is Cardinality.TO_ONE:
            joined.add(r.name)
            continue
        only_in_predicate = r.name not in projected
        all_conjuncts = (r.name not in in_any
                         or (r.name in in_top_level_and
                             and not _mixed_into_non_conjunct(q.where, r, model)))
        if only_in_predicate and all_conjuncts:
            semi.add(r.name)
        else:
            joined.add(r.name)
            fanning.add(r.name)

    return Plan(frozenset(joined), frozenset(semi), frozenset(fanning))


def _mixed_into_non_conjunct(p, r, model) -> bool:
    """这条关系有没有出现在**非**顶层 AND 的位置（OR / NOT 里面）。"""
    for c in _conjuncts(p):
        if not isinstance(c, (And, Or, Not)):
            continue                                     # 顶层叶子，安全
        if r.name in _relations_of(_fields_in([c]), model):
            return True
    return False


def _conjuncts(p) -> list:
    if p is None:
        return []
    if isinstance(p, And):
        out = []
        for x in p.operands:
            out.extend(_conjuncts(x))
        return out
    return [p]


def _projected_fields(q: Query) -> set[str]:
    return {p.field for p in q.select if isinstance(p, DimensionProjection)}


def _fields_in(ps) -> set[str]:
    out: set[str] = set()
    for p in ps:
        _collect(p, out)
    return out


def _collect(p, out: set[str]) -> None:
    if p is None:
        return
    if isinstance(p, (And, Or)):
        for x in p.operands:
            _collect(x, out)
    elif isinstance(p, Not):
        _collect(p.operand, out)
    else:
        out.add(p.field)


def _relations_of(fields: set[str], model: ModelSpec) -> set[str]:
    out: set[str] = set()
    for name in fields:
        f = model.field(name)
        if f is not None and f.from_ is not None:
            out.add(f.from_)
    return out
