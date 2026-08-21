"""紧凑绑定 HTTP 网关的端到端测试。"""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import pytest

from sqp.gateway import serve
from sqp.validator import ModelRegistry, load_model

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="module")
def base_url():
    registry = ModelRegistry().register(load_model(CONFORMANCE / "model.hotel_trade.json"))
    server, port = serve(registry, port=0)
    yield f"http://localhost:{port}"
    server.shutdown()


def _get(url):
    try:
        with urllib.request.urlopen(url) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


def test_echo_canonical_desugars(base_url):
    """?echo=canonical 让调用方从紧凑形式平滑升级到规范形式。"""
    qs = urllib.parse.urlencode({
        "select": "seller_nick,order_time:day,gmv,gmv@avg",
        "city": "北京,上海",
        "order_time": "2026-08-01..2026-08-21",
        "orderBy": "gmv:desc:last",
        "limit": "10",
        "tenant": "fliggy", "actor": "user:1", "purpose": "demo",
        "echo": "canonical",
    })
    status, body = _get(f"{base_url}/v1/models/hotel_trade/rows?{qs}")

    assert status == 200
    c = body["canonical"]
    assert [p["as"] for p in c["select"]] == ["seller_nick", "order_time", "gmv", "gmv_avg"]
    assert c["where"]["type"] == "and"
    assert c["where"]["operands"][0]["type"] == "in"
    assert c["where"]["operands"][1]["type"] == "between"
    assert c["orderBy"] == [{"ref": "gmv", "direction": "desc", "nulls": "last"}]
    assert c["page"] == {"limit": 10}


def test_error_uses_http_status_and_param_name_target(base_url):
    """HTTP 允许 4xx 带 body，所以错误信封可以直接随状态码返回。"""
    qs = urllib.parse.urlencode({
        "select": "city", "mobile.op": "like", "mobile": "138%",
        "mobile.escape": "\\", "tenant": "t", "actor": "a", "purpose": "p",
    })
    status, body = _get(f"{base_url}/v1/models/hotel_trade/rows?{qs}")

    assert status == 400                       # INVALID_REQUEST -> 400
    assert body["error"]["code"] == "OP_NOT_ALLOWED_ON_FIELD"
    assert body["error"]["target"] == "mobile.op"     # 指向用户实际写的参数
    assert body["error"]["retryable"] is False


def test_all_violations_returned_not_just_first(base_url):
    qs = urllib.parse.urlencode({
        "select": "city", "nope": "1", "limit": "5000",
        "tenant": "t", "actor": "a", "purpose": "p",
    })
    status, body = _get(f"{base_url}/v1/models/hotel_trade/rows?{qs}")
    codes = {v["code"] for v in body["violations"]}
    assert {"FIELD_NOT_FOUND", "LIMIT_EXCEEDS_MAX"} <= codes
    assert {v["target"] for v in body["violations"]} == {"nope", "limit"}


def test_unknown_modifier_rejected(base_url):
    """严格模式：未知修饰符一律报错，绝不静默忽略。"""
    qs = "select=city&city.xyz=1&city=%E5%8C%97%E4%BA%AC&tenant=t&actor=a&purpose=p"
    status, body = _get(f"{base_url}/v1/models/hotel_trade/rows?{qs}")
    assert status == 400
    assert body["error"]["code"] == "COMPACT_UNKNOWN_MODIFIER"
    assert body["error"]["target"] == "city.xyz"


def test_model_metadata_drives_ui(base_url):
    status, body = _get(f"{base_url}/v1/models/hotel_trade")
    assert status == 200
    by_name = {f["name"]: f for f in body["fields"]}
    assert by_name["mobile"]["allowedOps"] == ["eq", "in"]
    assert by_name["note"]["allowedOps"] == ["like", "startsWith"]
    assert by_name["audit_note"]["allowedOps"] == []
    assert body["operators"][0]["name"] == "x:geo:within"
    assert "rowFilter" not in body          # 行级安全谓词不对外暴露


def test_list_models(base_url):
    status, body = _get(f"{base_url}/v1/models")
    assert status == 200
    assert [m["name"] for m in body["models"]] == ["hotel_trade"]


def test_unknown_model_404(base_url):
    status, body = _get(f"{base_url}/v1/models/nope")
    assert status == 404
    assert body["error"]["code"] == "MODEL_NOT_FOUND"
