"""引擎能力三态一致性套件（Python 侧）。

native 放行；emulated 放行并发 warning；unsupported 拒绝。
没有第四种「静默降级」。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sqp.validator import (
    Capability, CapabilitySupport, EngineSpec, ModelRegistry, QueryValidator,
    WarningCode, load_model,
)

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def validator() -> QueryValidator:
    reg = (ModelRegistry()
           .register(load_model(CONFORMANCE / "model.hotel_trade.json"))
           .register(load_model(CONFORMANCE / "model.hotel_trade_mc.json"))
           .register(load_model(CONFORMANCE / "model.hotel_trade_none.json")))
    return QueryValidator(reg)


def _keys(items):
    return sorted(f"{x['code']} @ {x['target']}" for x in (items or []))


def _cases():
    data = json.loads((CONFORMANCE / "capability-cases.json").read_text(encoding="utf-8"))
    return [
        pytest.param(c["query"], c["expect"]["valid"],
                     _keys(c["expect"].get("violations")),
                     _keys(c["expect"].get("warnings")), id=c["name"])
        for c in data["cases"]
    ]


@pytest.mark.parametrize("query,expect_valid,violations,warnings", _cases())
def test_capability_conforms(validator, query, expect_valid, violations, warnings):
    r = validator.validate_json(query)
    assert r.keys == violations
    assert r.warning_keys == warnings
    assert r.valid is expect_valid


def test_undeclared_capability_defaults_to_unsupported():
    """默认拒绝：能力声明是「每个引擎写一次」的成本，
    漏声明导致的运行时失败却要每个调用方各痛一次。"""
    e = EngineSpec("mysql", {Capability.OR_PREDICATE: CapabilitySupport.NATIVE})
    assert e.support(Capability.OR_PREDICATE) is CapabilitySupport.NATIVE
    assert e.support(Capability.TIME_FILL) is CapabilitySupport.UNSUPPORTED
    assert e.support(Capability.NULLS_ORDERING) is CapabilitySupport.UNSUPPORTED


def test_emulated_never_fails_but_always_warns(validator):
    """能模拟的照跑，但绝不静默 —— 调用方有权知道底下换了实现。"""
    r = validator.validate_json({
        "model": "hotel_trade_mc",
        "select": [{"kind": "measure", "measure": "gmv", "as": "g"}],
        "orderBy": [{"ref": "g", "direction": "desc", "nulls": "last"}],
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    })
    assert r.valid
    assert len(r.warnings) == 1
    assert r.warnings[0].code == WarningCode.CAPABILITY_EMULATED
    assert "maxcompute" in r.warnings[0].message


def test_no_engine_block_disables_capability_checking(validator):
    """存量模型不受影响：不声明 engine 就不做能力检查。"""
    q = {
        "model": "hotel_trade",
        "select": [{"kind": "dimension", "field": "order_time", "granularity": "day",
                    "fill": {"mode": "zero", "range": "queryBounds"}, "as": "ds"}],
        "orderBy": [{"ref": "ds", "direction": "desc", "nulls": "last"}],
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    }
    r = validator.validate_json(q)
    assert r.valid
    assert r.warnings == ()

    # 同一个查询换到声明了 engine 的模型上就会被挡住
    q2 = dict(q, model="hotel_trade_mc")
    r2 = validator.validate_json(q2)
    assert not r2.valid
    assert r2.keys == ["CAPABILITY_NOT_SUPPORTED @ /select/0/fill"]


def test_capability_map_matches_enum():
    """能力清单不该膨胀：capabilityMap 与 Capability 枚举必须一一对应。"""
    data = json.loads((CONFORMANCE / "capability-cases.json").read_text(encoding="utf-8"))
    assert sorted(data["capabilityMap"]) == sorted(c.value for c in Capability)


def test_every_capability_has_a_rejection_case_on_the_engine_that_supports_nothing():
    """每一项能力都必须有一条「在什么都不支持的引擎上被拒」的用例。

    「unsupported 必须被拒」这条不变量，**只对真的有画像声明它 unsupported 的
    能力生效**。而 orPredicate / notPredicate / filteredMeasure /
    cursorPagination / nullsOrdering 在三个真方言上处处 native ——
    校验器要是压根没接它们，**没有任何一条用例会红**，因为那条分支永远走不到。

    hotel_trade_none 把九项**全部**声明为 unsupported，于是每一条分支都有人走。
    这条用例守的是「别再漏」：加第十项能力时忘了写拒绝用例，这里就红。
    """
    data = json.loads((CONFORMANCE / "capability-cases.json").read_text(encoding="utf-8"))
    by_name = {c["name"]: c for c in data["cases"]}

    missing = []
    for cap in Capability:
        want = f"cap/none/{cap.value}"
        case = by_name.get(want)
        if case is None:
            missing.append(want)
            continue
        assert case["query"]["model"] == "hotel_trade_none", (
            f"{want} 必须打在什么都不支持的画像上，否则证明不了那条分支走得到")
        assert any(v["code"] == "CAPABILITY_NOT_SUPPORTED"
                   for v in case["expect"]["violations"]), (
            f"{want} 必须期望 CAPABILITY_NOT_SUPPORTED")

    assert missing == [], f"这些能力没有「被拒」的用例 —— 校验器漏接它们不会有人发现: {missing}"
