"""引擎画像文件与共享引用。

engines/*.json 是从 Java 侧的 Dialect 实现导出的 —— 画像属于**引擎**而非模型，
一份画像被所有跑在该引擎上的模型共享。这正是「未声明的能力默认拒绝」
划得来的原因：成本只是「每个引擎写一次」。
"""

from __future__ import annotations

from pathlib import Path

import pytest

from sqp.validator import (
    Capability, CapabilitySupport, Fn, ModelRegistry, QueryValidator,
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


def test_every_profile_declares_every_neutral_function(engines):
    """函数闭集不长，但每个引擎都必须逐条表态 —— 未声明即不支持。

    「默认拒绝」在这里的成本就是「每个引擎写一次」，而收益是：新加一个中性函数时，
    没跟上的引擎会立刻表现为「模型装不上去」，而不是运行期报语法错。
    """
    for spec in engines.values():
        missing = [f.value for f in Fn if f not in spec.functions]
        assert not missing, f"{spec.family} 未声明: {missing}"


def test_split_part_is_the_one_function_the_engines_disagree_on(engines):
    """「函数三态」需要有东西可证伪 —— 全部 native 的清单证明不了默认拒绝在工作。

    MySQL 只能用 ``SUBSTRING_INDEX`` 凑 ``split_part``，而越界时两者结果不同
    （前者给最后一段，后者给空串）。**不等价的近似实现应当声明 unsupported，
    不是 emulated** —— 这正是「引擎自作主张换近似实现」那类最难查的 bug。
    """
    assert engines["mysql"].supports_fn(Fn.SPLIT_PART) is CapabilitySupport.UNSUPPORTED
    assert engines["postgres"].supports_fn(Fn.SPLIT_PART) is CapabilitySupport.NATIVE
    assert engines["maxcompute"].supports_fn(Fn.SPLIT_PART) is CapabilitySupport.NATIVE

    # 且没有任何一个引擎拿 emulated 蒙混过关：对函数，等价要有人举证
    for spec in engines.values():
        for f in Fn:
            assert spec.supports_fn(f) is not CapabilitySupport.EMULATED, (spec.family, f)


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
        # groupable 必须显式给 —— 投影一个维度就是按它分组，而它默认为假（默认拒绝）
        "fields": [{"name": "note", "kind": "dimension", "type": "string",
                    "selectable": True, "filterable": True, "groupable": True,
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
