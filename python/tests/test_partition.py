"""分区裁剪约束一致性套件（Python 侧）。

在协议层挡住没带分区谓词的查询，而不是让它跑起来扫几个 PB。
与 maxBytesScanned 互补：后者是事后闸门，前者是事前拒绝。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sqp.validator import ModelRegistry, QueryValidator, covers, load_model
from sqp.validator.reader import QueryReader
from sqp.validator.errors import Violations

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def validator() -> QueryValidator:
    reg = (ModelRegistry()
           .register(load_model(CONFORMANCE / "model.hotel_trade.json"))
           .register(load_model(CONFORMANCE / "model.hotel_trade_part.json")))
    return QueryValidator(reg)


def _cases():
    data = json.loads((CONFORMANCE / "partition-cases.json").read_text(encoding="utf-8"))
    return [
        pytest.param(c["query"], c["expect"]["valid"],
                     sorted(f"{v['code']} @ {v['target']}"
                            for v in c["expect"].get("violations", [])),
                     id=c["name"])
        for c in data["cases"]
    ]


@pytest.mark.parametrize("query,expect_valid,expected", _cases())
def test_partition_conforms(validator, query, expect_valid, expected):
    r = validator.validate_json(query)
    assert r.keys == expected
    assert r.valid is expect_valid


def _pred(d):
    v = Violations()
    node = QueryReader(v)._predicate(d, "/where")
    assert not v, f"fixture 本身不合法: {[x.key() for x in v.items]}"
    return node


def test_or_requires_all_branches_to_cover():
    """最容易写错的一条：A OR B 里只有 A 带分区谓词，
    引擎仍然要扫 B 覆盖的全部分区。"""
    one_branch = _pred({"type": "or", "operands": [
        {"type": "eq", "field": "ds", "value": {"t": "string", "v": "20260820"}},
        {"type": "eq", "field": "city", "value": {"t": "string", "v": "上海"}}]})
    both_branches = _pred({"type": "or", "operands": [
        {"type": "eq", "field": "ds", "value": {"t": "string", "v": "20260820"}},
        {"type": "eq", "field": "ds", "value": {"t": "string", "v": "20260821"}}]})
    assert covers(one_branch, "ds") is False
    assert covers(both_branches, "ds") is True


def test_and_needs_only_one_branch():
    node = _pred({"type": "and", "operands": [
        {"type": "eq", "field": "city", "value": {"t": "string", "v": "北京"}},
        {"type": "eq", "field": "ds", "value": {"t": "string", "v": "20260820"}}]})
    assert covers(node, "ds") is True


def test_negation_never_covers():
    """取反不缩小扫描范围。"""
    node = _pred({"type": "not", "operand":
                  {"type": "eq", "field": "ds", "value": {"t": "string", "v": "20260820"}}})
    assert covers(node, "ds") is False


def test_non_pruning_operators_do_not_cover():
    """ne / notIn / isNull 这类不缩小扫描范围，一律不算覆盖。"""
    for d in [
        {"type": "ne", "field": "ds", "value": {"t": "string", "v": "20260820"}},
        {"type": "notIn", "field": "ds", "values": [{"t": "string", "v": "20260820"}]},
        {"type": "isNotNull", "field": "ds"},
        {"type": "like", "field": "ds", "pattern": "2026%", "escape": "\\"},
    ]:
        assert covers(_pred(d), "ds") is False, d["type"]


def test_empty_and_does_not_cover():
    """空 and 恒真 —— 恒真意味着不限定任何分区。"""
    assert covers(_pred({"type": "and", "operands": []}), "ds") is False


def test_model_without_physical_has_no_constraint(validator):
    r = validator.validate_json({
        "model": "hotel_trade",
        "select": [{"kind": "dimension", "field": "city", "as": "c"}],
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    })
    assert r.valid
