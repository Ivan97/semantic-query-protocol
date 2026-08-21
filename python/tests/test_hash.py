"""规范形式与查询指纹的**跨语言**契约（Python 侧）。

``queryHash`` 是拿来做结果缓存与幂等键的，所以它必须跨实现相同。此前不是：
Java 侧算的是 ``record.toString()`` 拼接、Python 侧（``server.py``）算的是
protobuf 字节 —— 字段名都叫 ``queryHash``，值永远对不上。

``conformance/hash-cases.json`` 把三样东西钉死：规范形式串、指纹覆盖的那个串、
以及指纹本身。三者都能用 ``sha256sum`` 手工复核 —— 指纹不是只有实现自己知道的魔数。
"""

from __future__ import annotations

import glob
import hashlib
import json
from dataclasses import replace
from pathlib import Path

import pytest

from sqp.validator import ModelRegistry, QueryValidator, load_model
from sqp.validator.ast import QueryOptions
from sqp.validator.writer import canonical_string, query_hash

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="session")
def validator():
    reg = ModelRegistry()
    for f in sorted(glob.glob(str(CONFORMANCE / "model.*.json"))):
        reg.register(load_model(f))
    return QueryValidator(reg)


def _cases():
    data = json.loads((CONFORMANCE / "hash-cases.json").read_text(encoding="utf-8"))
    return [pytest.param(c, id=c["name"]) for c in data["cases"]]


@pytest.mark.parametrize("case", _cases())
def test_canonical_form_is_byte_for_byte_what_the_contract_says(validator, case):
    r = validator.validate_json(case["query"])
    assert r.valid, r.keys
    assert canonical_string(r.query) == case["canonical"]


@pytest.mark.parametrize("case", _cases())
def test_fingerprint_covers_the_semantic_segment_only(validator, case):
    r = validator.validate_json(case["query"])
    assert r.valid
    semantic = replace(r.query, context=None, options=QueryOptions())
    assert canonical_string(semantic) == case["semanticCanonical"]


@pytest.mark.parametrize("case", _cases())
def test_query_hash_matches_the_contract(validator, case):
    r = validator.validate_json(case["query"])
    assert r.valid
    assert query_hash(r.query) == case["queryHash"]


@pytest.mark.parametrize("case", _cases())
def test_pinned_hash_is_reproducible_by_hand(case):
    """指纹不是魔数：它就是 sha256(semanticCanonical) 的前 8 字节。

    这条独立于实现重算一遍 —— 契约文件里的三个字段必须自洽，
    换句话说任何人拿 ``sha256sum`` 都能复核。
    """
    digest = hashlib.sha256(case["semanticCanonical"].encode("utf-8")).hexdigest()
    assert case["queryHash"] == f"sha256:{digest[:16]}"


def test_key_order_and_non_semantic_segments_do_not_move_the_fingerprint():
    """三条用例语义完全一样，只是键序不同、带不带 options 不同。

    指纹必须完全相同 —— 否则结果缓存会按「调用方怎么敲键盘」分片。
    """
    data = json.loads((CONFORMANCE / "hash-cases.json").read_text(encoding="utf-8"))
    by_name = {c["name"]: c for c in data["cases"]}
    minimal = by_name["hash/minimal"]["queryHash"]
    assert by_name["hash/key-order-is-normalized"]["queryHash"] == minimal
    assert by_name["hash/context-and-options-do-not-change-the-fingerprint"]["queryHash"] == minimal

    # 但 canonical 是**完整**的规范形式，options 在里面必须看得见 ——
    # 指纹和规范形式覆盖的范围不同，这一点别混
    assert (by_name["hash/context-and-options-do-not-change-the-fingerprint"]["canonical"]
            != by_name["hash/minimal"]["canonical"])
