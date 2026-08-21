"""JSON Schema 契约测试。

README 宣称「schema 即契约」—— 这组测试让它名副其实：schema 不是文档摆设，
而是一组可执行断言，且必须与读取器的结构性裁决**完全一致**。
"""

from __future__ import annotations

import glob
import json
from pathlib import Path

import jsonschema
import pytest

from sqp.validator import ModelRegistry, QueryValidator, load_model

ROOT = Path(__file__).resolve().parents[2]
SCHEMA = ROOT / "schema"
CONFORMANCE = ROOT / "conformance"

#: schema 能表达的结构性错误码。
#: TIMEZONE_UNKNOWN 需要运行时的时区库，JSON Schema 表达不了 —— 如实排除。
SCHEMA_EXPRESSIBLE = frozenset({
    "UNKNOWN_FIELD", "PREDICATE_TYPE_MISSING", "PREDICATE_TYPE_UNKNOWN",
    "NOT_MISSING_OPERAND", "BETWEEN_BOUND_MISSING", "LITERAL_MALFORMED",
    "PROJECTION_KIND_MISSING", "ENUM_VALUE_UNKNOWN", "DURATION_MALFORMED",
    "ANCHOR_UNKNOWN",
    # granularity 与 datePart 互斥 —— JSON Schema 用 not/required 就能表达，
    # 所以它必须两层都拒，不能只有校验器拒
    "DATE_PART_WITH_GRANULARITY",
})

CASE_FILES = ["cases.json", "capability-cases.json", "partition-cases.json", "hint-cases.json"]


@pytest.fixture(scope="session")
def query_schema():
    s = json.loads((SCHEMA / "query.schema.json").read_text(encoding="utf-8"))
    jsonschema.Draft202012Validator.check_schema(s)
    return jsonschema.Draft202012Validator(s)


@pytest.fixture(scope="session")
def model_schema():
    s = json.loads((SCHEMA / "model.schema.json").read_text(encoding="utf-8"))
    jsonschema.Draft202012Validator.check_schema(s)
    return jsonschema.Draft202012Validator(s)


@pytest.fixture(scope="session")
def validator():
    reg = ModelRegistry()
    for f in sorted(glob.glob(str(CONFORMANCE / "model.*.json"))):
        reg.register(load_model(f))
    return QueryValidator(reg)


def _all_queries():
    out = []
    for f in CASE_FILES:
        for c in json.loads((CONFORMANCE / f).read_text(encoding="utf-8"))["cases"]:
            out.append(pytest.param(c["query"], id=f"{f}:{c['name']}"))
    return out


@pytest.mark.parametrize("query", _all_queries())
def test_schema_agrees_with_reader(query_schema, validator, query):
    """schema 的结构裁决必须与读取器完全一致 —— 一边接受另一边拒绝就是漂移。"""
    schema_ok = query_schema.is_valid(query)
    codes = {k.split(" @ ")[0] for k in validator.validate_json(query).keys}
    reader_shape_bad = bool(codes & SCHEMA_EXPRESSIBLE)
    assert schema_ok is not reader_shape_bad, (
        f"schema_ok={schema_ok} 但读取器结构性错误={sorted(codes & SCHEMA_EXPRESSIBLE)}；"
        f"schema 首条错误：{[e.message for e in list(query_schema.iter_errors(query))[:1]]}")


@pytest.mark.parametrize("path", sorted(glob.glob(str(CONFORMANCE / "model.*.json"))))
def test_shipped_models_match_model_schema(model_schema, path):
    errs = sorted(model_schema.iter_errors(json.loads(Path(path).read_text(encoding="utf-8"))),
                  key=lambda e: list(e.path))
    assert not errs, [f"{list(e.path)}: {e.message}" for e in errs[:3]]


def test_schema_is_load_bearing(query_schema):
    """反向确认：schema 真的会拒绝形状错误的请求，不是永远返回 True。"""
    for bad in [
        {"model": "m", "select": [], "nope": 1},                                  # 未知键
        {"model": "m", "select": [{"kind": "wat", "field": "x"}]},                 # kind 非法
        {"model": "m", "select": [], "where": {"field": "x"}},                     # 缺 type
        {"model": "m", "select": [], "where": {"type": "matches", "field": "x"}},  # 未知 type
        {"model": "m", "select": [], "where": {"type": "not"}},                    # not 缺 operand
        {"model": "m", "select": [],
         "where": {"type": "between", "field": "x", "lower": None}},               # 缺 upper
        {"model": "m", "select": [{"kind": "dimension", "field": "d",
                                   "granularity": "fortnight"}]},                  # 枚举非法
    ]:
        assert not query_schema.is_valid(bad), bad
