"""紧凑绑定（query string）一致性套件（Python 侧）。

同一份 conformance/compact-cases.json 同时驱动 Java 与 Python，
两者必须产出完全相同的规范形式，或完全相同的 (code, target) 集合。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sqp.validator import CompactParser, ModelRegistry, QueryValidator, load_model

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def registry() -> ModelRegistry:
    return ModelRegistry().register(load_model(CONFORMANCE / "model.hotel_trade.json"))


@pytest.fixture(scope="session")
def parser(registry) -> CompactParser:
    return CompactParser(registry)


def _cases():
    data = json.loads((CONFORMANCE / "compact-cases.json").read_text(encoding="utf-8"))
    out = []
    for c in data["cases"]:
        expected = sorted(
            f"{v['code']} @ {v['target']}" for v in c["expect"].get("violations", [])
        )
        out.append(pytest.param(
            c["queryString"], c["expect"]["valid"],
            c["expect"].get("canonical"), expected, id=c["name"]))
    return out


@pytest.mark.parametrize("qs,expect_valid,canonical,expected", _cases())
def test_compact_conforms(parser, qs, expect_valid, canonical, expected):
    r = parser.parse("hotel_trade", qs)
    assert r.keys == expected
    assert r.valid is expect_valid
    if expect_valid:
        assert r.canonical == canonical, "脱糖结果与期望的规范形式不一致"


def test_compact_desugars_to_a_valid_canonical_query(parser, registry):
    """脱糖产物必须能通过规范形式校验器 —— 两种绑定共用同一套规则。"""
    validator = QueryValidator(registry)
    for param in _cases():
        qs, expect_valid = param.values[0], param.values[1]
        if not expect_valid:
            continue
        r = parser.parse("hotel_trade", qs)
        assert validator.validate_json(r.canonical).valid, qs


def test_errors_point_at_what_the_user_actually_wrote(parser):
    """紧凑形式的报错必须指向参数名，而不是脱糖后的 JSON Pointer。"""
    r = parser.parse("hotel_trade",
                     "select=city&mobile.op=like&mobile=138%25&mobile.escape=\\"
                     "&tenant=t&actor=a&purpose=p")
    assert not r.valid
    v = r.violations[0]
    assert v.code == "OP_NOT_ALLOWED_ON_FIELD"
    assert v.target == "mobile.op"      # 不是 /where/type
    assert "/" not in v.target


def test_type_never_guessed_from_literal(parser):
    """?seller_nick=0001 在 schema 声明为 string 时必须是字符串，不能变成数字 1。"""
    r = parser.parse("hotel_trade", "select=seller_nick&seller_nick=0001"
                                    "&tenant=t&actor=a&purpose=p")
    assert r.valid
    assert r.canonical["where"]["value"] == {"t": "string", "v": "0001"}


def test_compact_is_strictly_weaker_and_says_so(parser):
    """表达不了就报错，绝不猜测，并且明确指向规范形式。"""
    r = parser.parse("hotel_trade",
                     "select=city&geo_point.op=x:geo:within&geo_point=1.0,2.0"
                     "&tenant=t&actor=a&purpose=p")
    assert not r.valid
    assert r.violations[0].code == "COMPACT_UNSUPPORTED"
    assert "canonical" in r.violations[0].message.lower()


def test_unknown_modifier_is_rejected(parser):
    """严格模式：未知修饰符一律报错，绝不静默忽略。"""
    r = parser.parse("hotel_trade", "select=city&city.xyz=1&city=北京"
                                    "&tenant=t&actor=a&purpose=p")
    assert not r.valid
    assert r.violations[0].code == "COMPACT_UNKNOWN_MODIFIER"
    assert r.violations[0].target == "city.xyz"
