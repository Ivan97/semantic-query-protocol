"""引擎画像文件与共享引用。

engines/*.json 是从 Java 侧的 Dialect 实现导出的 —— 画像属于**引擎**而非模型，
一份画像被所有跑在该引擎上的模型共享。这正是「未声明的能力默认拒绝」
划得来的原因：成本只是「每个引擎写一次」。
"""

from __future__ import annotations

from pathlib import Path

import pytest

from sqp.validator import (
    Capability, CapabilitySupport, ModelRegistry, QueryValidator,
    load_engines, model_from_dict,
)

ROOT = Path(__file__).resolve().parents[2]


@pytest.fixture(scope="session")
def engines():
    return load_engines(ROOT / "engines")


def test_profiles_load(engines):
    assert sorted(engines) == ["maxcompute", "mysql", "postgres"]
    # 全部 9 项能力都必须声明齐 —— 导出自 Dialect 实现，天然完整
    for spec in engines.values():
        assert len(spec.capabilities) == len(list(Capability)), spec.family


def test_postgres_is_the_only_native_nulls_ordering(engines):
    """三态里第一个真正的 native，也是「emulated 语义等价」这句话的对照物。

    在 postgres 接进来之前，两个方言的 nullsOrdering 都是 emulated ——
    「模拟得语义等价」没有任何东西可以证伪它。现在同一条执行用例
    （order/nulls-last-emulated）在 mysql 与 postgres 上跑出相同结果，
    那句声明才算被验证过。
    """
    assert engines["postgres"].support(Capability.NULLS_ORDERING) is CapabilitySupport.NATIVE
    assert engines["mysql"].support(Capability.NULLS_ORDERING) is CapabilitySupport.EMULATED


def test_model_can_reference_a_shared_profile_by_name(engines):
    m = model_from_dict({"name": "m", "fields": [], "engine": "maxcompute"}, engines)
    assert m.engine.family == "maxcompute"
    assert m.engine.support(Capability.CASE_INSENSITIVE_MATCH) is CapabilitySupport.UNSUPPORTED
    assert m.engine.hint("splitSize") is not None


def test_referencing_a_missing_profile_fails_at_load_time(engines):
    """静默置空会让能力检查悄悄关掉 —— 那正是这套设计要消灭的失败模式。"""
    with pytest.raises(ValueError) as ex:
        model_from_dict({"name": "m", "fields": [], "engine": "nope"}, engines)
    assert "nope" in str(ex.value)
    assert "maxcompute" in str(ex.value), "报错应列出可用画像"


def test_shared_profile_drives_capability_checking(engines):
    """引用来的画像与内联的行为完全一致。"""
    model = model_from_dict({
        "name": "m",
        "fields": [{"name": "note", "kind": "dimension", "type": "string",
                    "selectable": True, "filterable": True,
                    "allowedOps": ["like"]}],
        "engine": "maxcompute",
    }, engines)
    v = QueryValidator(ModelRegistry().register(model))

    # maxcompute 声明 caseInsensitiveMatch: unsupported
    r = v.validate_json({
        "model": "m",
        "select": [{"kind": "dimension", "field": "note", "as": "n"}],
        "where": {"type": "like", "field": "note", "pattern": "%a%",
                  "escape": "\\", "ignoreCase": True},
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    })
    assert not r.valid
    assert r.keys == ["CAPABILITY_NOT_SUPPORTED @ /where/ignoreCase"]

    # nullsOrdering: emulated —— 放行但发 warning
    r2 = v.validate_json({
        "model": "m",
        "select": [{"kind": "dimension", "field": "note", "as": "n"}],
        "orderBy": [{"ref": "n", "nulls": "last"}],
        "context": {"tenant": "t", "actor": "a", "purpose": "p"},
    })
    assert r2.valid
    assert r2.warning_keys == ["CAPABILITY_EMULATED @ /orderBy/0/nulls"]
