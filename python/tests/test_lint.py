"""模型定义 lint 一致性套件（Python 侧）。

JSON Schema 管形状，lint 管语义 —— 那些形状合法、但配出来根本没法用的模型。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sqp.validator import lint, lint_document, load_model
from sqp.validator.spec import model_from_dict

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


def _cases():
    data = json.loads((CONFORMANCE / "lint-cases.json").read_text(encoding="utf-8"))
    return [
        pytest.param(c["model"],
                     sorted(f"{v['code']} @ {v['target']}" for v in c["expect"]["violations"]),
                     sorted(f"{w['code']} @ {w['target']}" for w in c["expect"]["warnings"]),
                     id=c["name"])
        for c in data["cases"]
    ]


@pytest.mark.parametrize("model,violations,warnings", _cases())
def test_lint_conforms(model, violations, warnings):
    r = lint_document(model)
    assert r.keys == violations
    assert r.warning_keys == warnings


@pytest.mark.parametrize("name", ["hotel_trade", "hotel_trade_mc", "hotel_trade_part",
                                 "hotel_visit", "hotel_trade_rel"])
def test_shipped_models_are_clean(name):
    """本仓库自带的模型必须 lint 干净 —— 用例夹具自己先立得住。"""
    r = lint(load_model(CONFORMANCE / f"model.{name}.json"))
    assert r.ok, r.keys


def test_unusable_partition_model_is_caught():
    """最有价值的一条：分区键指向不可过滤的字段，
    schema 挑不出毛病，但这个模型的每一次查询都会被拒绝。"""
    r = lint(model_from_dict({
        "name": "trap", "fields": [
            {"name": "ds", "kind": "dimension", "type": "date",
             "filterable": False, "allowedOps": []}],
        "physical": {"partitionKeys": [{"field": "ds", "required": True}]},
    }))
    assert not r.ok
    assert r.violations[0].code == "MODEL_PARTITION_FIELD_UNUSABLE"
    assert "every query" in r.violations[0].message
