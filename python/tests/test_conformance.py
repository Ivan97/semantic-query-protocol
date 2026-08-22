"""跨语言一致性套件（Python 侧）。

同一份 conformance/cases.json 同时驱动 Java 与 Python 两个校验器，
两者必须对每条用例给出完全相同的 (code, target) 集合。

这才是「schema 即契约」的实际含义：契约不是文档里的一段描述，
而是一组任何实现都必须通过的可执行断言。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sqp.validator import ModelRegistry, QueryValidator, load_model

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def validator() -> QueryValidator:
    """注册全部 fixture —— 用例自己在 query.model 里指定用哪个。"""
    registry = ModelRegistry()
    for path in sorted(CONFORMANCE.glob("model.*.json")):
        registry.register(load_model(path))
    return QueryValidator(registry)


def _cases():
    data = json.loads((CONFORMANCE / "cases.json").read_text(encoding="utf-8"))
    out = []
    for c in data["cases"]:
        expected = sorted(
            f"{v['code']} @ {v['target']}" for v in c["expect"].get("violations", [])
        )
        warnings = sorted(
            f"{w['code']} @ {w['target']}" for w in c["expect"].get("warnings", [])
        )
        out.append(pytest.param(c["query"], c["expect"]["valid"], expected, warnings,
                                id=c["name"]))
    return out


@pytest.mark.parametrize("query,expect_valid,expected,warnings", _cases())
def test_conforms(validator, query, expect_valid, expected, warnings):
    result = validator.validate_json(query)
    assert result.keys == expected
    assert result.valid is expect_valid
    # 告警也逐条钉住。没写 expect.warnings 的用例断言**一条都没有** ——
    # 只在写了的时候才比对，等于给「多冒出一条告警」开了后门
    assert result.warning_keys == warnings
    if result.valid:
        assert result.query is not None, "a valid result must carry the parsed Query"


def test_every_violation_carries_a_json_pointer(validator):
    for param in _cases():
        query = param.values[0]
        for v in validator.validate_json(query).violations:
            assert v.target == "" or v.target.startswith("/"), f"bad pointer: {v.target}"
            assert v.message.strip(), f"missing message for {v.code}"


def test_default_deny_is_the_default(validator):
    """协议的核心主张之一：字段能力未声明即拒绝。"""
    result = validator.validate_json({
        "model": "hotel_trade",
        "select": [{"kind": "dimension", "field": "city", "as": "c"}],
        "where": {"type": "eq", "field": "audit_note", "value": {"t": "string", "v": "x"}},
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    })
    assert not result.valid
    assert result.violations[0].code == "FIELD_NOT_FILTERABLE"


def test_no_neutralizing_operator_exists(validator):
    """恒真运算符是一个过滤器绕过原语，协议中不提供，扩展命名空间也不得注册。"""
    for op in ("x:sys:alwaysTrue", "x:any:alwaysFalse", "x:foo:noop"):
        result = validator.validate_json({
            "model": "hotel_trade",
            "select": [{"kind": "dimension", "field": "city", "as": "c"}],
            "where": {"type": op, "field": "city", "args": []},
            "context": {"tenant": "t", "actor": "a", "purpose": "p"},
        })
        assert not result.valid
        assert result.violations[0].code == "RESERVED_OP_NAME", op
