"""执行提示白名单一致性套件（Python 侧）。

未声明即拒绝 —— 绝不自由 KV 透传。
名字必须是协议中立的语义名，不是引擎原生名。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sqp.validator import ModelRegistry, QueryValidator, load_model

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def validator() -> QueryValidator:
    reg = (ModelRegistry()
           .register(load_model(CONFORMANCE / "model.hotel_trade.json"))
           .register(load_model(CONFORMANCE / "model.hotel_trade_mc.json")))
    return QueryValidator(reg)


def _cases():
    data = json.loads((CONFORMANCE / "hint-cases.json").read_text(encoding="utf-8"))
    return [
        pytest.param(c["query"], c["expect"]["valid"],
                     sorted(f"{v['code']} @ {v['target']}"
                            for v in c["expect"].get("violations", [])),
                     id=c["name"])
        for c in data["cases"]
    ]


@pytest.mark.parametrize("query,expect_valid,expected", _cases())
def test_hint_conforms(validator, query, expect_valid, expected):
    r = validator.validate_json(query)
    assert r.keys == expected
    assert r.valid is expect_valid


def test_engine_native_names_are_never_accepted(validator):
    """调用方代码绑死引擎，正是自由透传最大的代价。"""
    for native in ["odps.sql.mapper.split.size", "hive.exec.reducers.max",
                   "presto.query.max-memory"]:
        r = validator.validate_json({
            "model": "hotel_trade_mc",
            "select": [{"kind": "dimension", "field": "city", "as": "c"}],
            "options": {"hints": {native: 1}},
            "context": {"tenant": "t", "actor": "a", "purpose": "p"},
        })
        assert not r.valid, native
        assert r.violations[0].code == "HINT_NOT_DECLARED"


def test_default_is_always_deny_even_without_engine_profile(validator):
    """模型没有引擎画像时，任何 hint 都是未声明的。

    这是刻意的：hint 的默认必须永远是拒绝，否则自由透传就从后门溜回来了。
    """
    r = validator.validate_json({
        "model": "hotel_trade",       # 没有 engine 块
        "select": [{"kind": "dimension", "field": "city", "as": "c"}],
        "options": {"hints": {"splitSize": 256}},
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    })
    assert not r.valid
    assert r.violations[0].code == "HINT_NOT_DECLARED"


def test_range_and_enum_are_enforced(validator):
    base = {"model": "hotel_trade_mc",
            "select": [{"kind": "dimension", "field": "city", "as": "c"}],
            "context": {"tenant": "t", "actor": "a", "purpose": "p"}}
    for hints, code in [({"splitSize": 16}, "HINT_OUT_OF_RANGE"),
                        ({"splitSize": 4096}, "HINT_OUT_OF_RANGE"),
                        ({"engineMode": "turbo"}, "HINT_OUT_OF_RANGE"),
                        ({"dryRun": 1}, "HINT_TYPE_MISMATCH")]:
        r = validator.validate_json({**base, "options": {"hints": hints}})
        assert not r.valid and r.violations[0].code == code, hints
