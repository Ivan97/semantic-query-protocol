"""规范形式 writer（Python 侧）。

协议此前只有读没有写 —— 于是「读取器与 AST 是无损的」这句话从来没被证明过。

判据不是新编的：紧凑绑定脱糖出来的规范形式（``compact-cases.json`` 里的
``canonical``）必须是这个 writer 的**不动点**。那些向量早就在，两个语言也早就
对着它们跑绿 —— 拿它当判据，等于让 writer 和已经立住的那份契约对齐，
而不是自己发明一个「规范」。
"""

from __future__ import annotations

import glob
import json
from pathlib import Path

import pytest

from sqp.validator import ModelRegistry, QueryValidator, load_model
from sqp.validator.writer import canonical_string, write

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def validator():
    reg = ModelRegistry()
    for f in sorted(glob.glob(str(CONFORMANCE / "model.*.json"))):
        reg.register(load_model(f))
    return QueryValidator(reg)


def _canonical_vectors():
    data = json.loads((CONFORMANCE / "compact-cases.json").read_text(encoding="utf-8"))
    return [pytest.param(c["expect"]["canonical"], id=c["name"])
            for c in data["cases"]
            if c["expect"].get("valid") and c["expect"].get("canonical")]


def _valid_queries():
    data = json.loads((CONFORMANCE / "cases.json").read_text(encoding="utf-8"))
    return [pytest.param(c["query"], id=c["name"])
            for c in data["cases"] if c["expect"].get("valid")]


@pytest.mark.parametrize("canonical", _canonical_vectors())
def test_writer_is_a_fixed_point_of_the_canonical_form(validator, canonical):
    r = validator.validate_json(canonical)
    assert r.valid, r.keys
    assert write(r.query) == canonical


@pytest.mark.parametrize("query", _valid_queries())
def test_read_then_write_then_read_yields_the_same_query(validator, query):
    """无损性：写出来再读回去，AST 必须一模一样。

    这是 writer 最基本的义务，也是「读取器无损」这句话的证据。
    """
    first = validator.validate_json(query)
    assert first.valid, first.keys

    written = write(first.query)
    second = validator.validate_json(written)
    assert second.valid, f"写出来的 JSON 自己没通过校验: {second.keys}"
    assert first.query == second.query


@pytest.mark.parametrize("query", _valid_queries())
def test_writing_is_idempotent(validator, query):
    """幂等：写第二遍必须逐字节相同。不幂等就意味着指纹会漂。"""
    first = validator.validate_json(query)
    once = canonical_string(first.query)
    twice = canonical_string(validator.validate_json(json.loads(once)).query)
    assert once == twice


def test_key_order_does_not_depend_on_how_the_caller_wrote_it(validator):
    """指纹要靠这条：同一个查询换个键序写，规范形式必须逐字节相同。

    否则「确定性指纹」就成了「调用方怎么敲键盘的指纹」。
    """
    a = {"model": "hotel_trade",
         "select": [{"kind": "dimension", "field": "city", "as": "c"}],
         "context": {"tenant": "t", "actor": "a", "purpose": "p"}}
    b = {"context": {"purpose": "p", "actor": "a", "tenant": "t"},
         "select": [{"as": "c", "field": "city", "kind": "dimension"}],
         "model": "hotel_trade"}
    assert (canonical_string(validator.validate_json(a).query)
            == canonical_string(validator.validate_json(b).query))


def test_hint_order_does_not_leak_into_the_canonical_form(validator):
    """hints 是映射。迭代顺序不该泄漏成指纹的一部分。

    用 hotel_trade_mc —— hints 走白名单，模型不声明引擎画像就一个都不许传。
    """
    a = {"model": "hotel_trade_mc",
         "select": [{"kind": "measure", "measure": "gmv", "as": "g"}],
         "context": {"tenant": "t", "actor": "a", "purpose": "p"},
         "options": {"hints": {"splitSize": 256, "priority": 3}}}
    b = {"model": "hotel_trade_mc",
         "select": [{"kind": "measure", "measure": "gmv", "as": "g"}],
         "context": {"tenant": "t", "actor": "a", "purpose": "p"},
         "options": {"hints": {"priority": 3, "splitSize": 256}}}
    ra = validator.validate_json(a)
    assert ra.valid, ra.keys
    sa = canonical_string(ra.query)
    assert sa == canonical_string(validator.validate_json(b).query)
    assert sa.index("priority") < sa.index("splitSize"), "hints 应按名字排序"


def test_unbounded_between_keeps_both_keys(validator):
    """「键缺失」与「显式无界」在协议里是两件事，writer 不能把它们压成一件。"""
    q = {"model": "hotel_trade",
         "select": [{"kind": "measure", "measure": "gmv", "as": "g"}],
         "where": {"type": "between", "field": "gmv",
                   "lower": {"t": "decimal", "v": "100"}, "upper": None,
                   "lowerInclusive": True, "upperInclusive": False},
         "context": {"tenant": "t", "actor": "a", "purpose": "p"}}
    r = validator.validate_json(q)
    assert r.valid, r.keys
    where = write(r.query)["where"]
    assert "upper" in where and where["upper"] is None
    assert "lowerInclusive" in where and "upperInclusive" in where


def test_canonical_string_has_no_incidental_whitespace(validator):
    """序列化形态本身也是契约的一部分 —— 指纹算的是这个串。

    Jackson 的 ObjectNode.toString() 无空格、非 ASCII 不转义，Python 侧
    必须逐字节对齐，否则两个实现算出的 hash 永远对不上。
    """
    q = {"model": "hotel_trade",
         "select": [{"kind": "dimension", "field": "city", "as": "c"}],
         "where": {"type": "eq", "field": "city", "value": {"t": "string", "v": "北京"}},
         "context": {"tenant": "t", "actor": "a", "purpose": "p"}}
    s = canonical_string(validator.validate_json(q).query)
    assert ", " not in s and '": ' not in s, f"不该有多余空白: {s}"
    assert "北京" in s, f"非 ASCII 不该被转义: {s}"
