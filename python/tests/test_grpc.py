"""gRPC 端到端测试。

覆盖：统一信封、结果列序、字段能力默认拒绝、protobuf presence 语义、
元数据发现、幂等、取消。
"""

from __future__ import annotations

from pathlib import Path

import grpc
import pytest

from sqp.server import serve
from sqp.v1 import common_pb2, predicate_pb2, query_pb2, service_pb2, service_pb2_grpc
from sqp.validator import ModelRegistry, load_model

CONFORMANCE = Path(__file__).resolve().parents[2] / "conformance"


@pytest.fixture(scope="module")
def _server():
    registry = ModelRegistry().register(load_model(CONFORMANCE / "model.hotel_trade.json"))
    server, port = serve(registry, port=0)
    channel = grpc.insecure_channel(f"localhost:{port}")
    yield channel
    channel.close()
    server.stop(0)


@pytest.fixture(scope="module")
def stub(_server):
    return service_pb2_grpc.QueryServiceStub(_server)


@pytest.fixture(scope="module")
def control(_server):
    """控制面。与数据面**不同的 service**——理由见 service.proto。

    参考实现把它们挂在同一个进程上只是图省事；生产里该是不同的部署单元。
    """
    return service_pb2_grpc.SemanticControlStub(_server)


def _ctx():
    return query_pb2.RequestContext(tenant="fliggy", actor="user:1", purpose="test")


def _valid_query():
    return query_pb2.Query(
        model="hotel_trade",
        select=[
            query_pb2.Projection(
                dimension=query_pb2.DimensionProjection(field="seller_nick"), alias="seller"),
            query_pb2.Projection(
                measure=query_pb2.MeasureProjection(measure="gmv"), alias="gmv"),
        ],
        where=predicate_pb2.Predicate(
            comparison=predicate_pb2.Comparison(
                field="seller_id", op=predicate_pb2.COMPARE_OP_EQ,
                value=common_pb2.Literal(int_value=2986476987))),
        context=_ctx(),
    )


def test_submit_succeeds_and_result_is_columnar(stub):
    resp = stub.Submit(service_pb2.SubmitRequest(query=_valid_query()))

    assert resp.status == service_pb2.QUERY_STATUS_SUCCEEDED
    assert resp.query_hash.startswith("sha256:")
    # schema 与请求的 select 顺序一致，columns 与 schema 按下标对齐
    assert [c.name for c in resp.result.schema] == ["seller", "gmv"]
    assert len(resp.result.columns) == len(resp.result.schema)
    assert resp.result.columns[0].values[0].startswith("seller_nick-")
    # unit 随 schema 返回，前端不必再查一次元数据
    assert resp.result.schema[1].unit == "CNY"
    assert resp.stats.row_count == 3
    assert resp.stats.truncated is False


def test_default_deny_blocks_like_on_mobile(stub):
    """字段能力默认拒绝：mobile 只允许 eq / in，不允许模糊匹配。"""
    q = _valid_query()
    q.where.CopyFrom(predicate_pb2.Predicate(
        text_match=predicate_pb2.TextMatch(
            field="mobile", op=predicate_pb2.TEXT_OP_LIKE, pattern="138%", escape="\\")))

    resp, call = stub.Submit.with_call(service_pb2.SubmitRequest(query=q))

    assert resp.status == service_pb2.QUERY_STATUS_FAILED
    assert resp.error.code == "OP_NOT_ALLOWED_ON_FIELD"
    assert resp.error.target == "/where/type"
    assert resp.error.category == service_pb2.ERROR_CATEGORY_INVALID_REQUEST
    assert resp.error.retryable is False

    # 基础设施无需解析 body 即可按类别路由
    md = dict(call.trailing_metadata())
    assert md["sqp-error-code"] == "OP_NOT_ALLOWED_ON_FIELD"
    assert md["sqp-error-category"] == "INVALID_REQUEST"
    assert md["sqp-grpc-equivalent"] == "INVALID_ARGUMENT"


def test_between_presence_distinguishes_missing_from_unbounded(stub):
    """protobuf 的 presence 语义天然区分「键缺失」与「显式无界」。"""
    # 只设 lower，upper 整个缺失 -> 报错
    missing = _valid_query()
    b = predicate_pb2.Between(field="gmv")
    b.lower.value.CopyFrom(common_pb2.Literal(decimal_value="100"))
    missing.where.CopyFrom(predicate_pb2.Predicate(between=b))
    resp = stub.Submit(service_pb2.SubmitRequest(query=missing))
    assert resp.error.code == "BETWEEN_BOUND_MISSING"
    assert resp.error.target == "/where/upper"

    # upper 显式声明无界 -> 通过
    ok = _valid_query()
    b2 = predicate_pb2.Between(field="gmv")
    b2.lower.value.CopyFrom(common_pb2.Literal(decimal_value="100"))
    b2.upper.unbounded = True
    ok.where.CopyFrom(predicate_pb2.Predicate(between=b2))
    resp2 = stub.Submit(service_pb2.SubmitRequest(query=ok))
    assert resp2.status == service_pb2.QUERY_STATUS_SUCCEEDED


#: 四个各自独立的问题。抽出来是为了让下面两条用例用【同一个查询】——
#: Validate 与 Submit 的差别只该在「做不做」，不该在「报多少」。
def _four_problems():
    return query_pb2.Query(
        model="hotel_trade",
        select=[
            query_pb2.Projection(
                dimension=query_pb2.DimensionProjection(field="nope"), alias="a"),
            query_pb2.Projection(
                measure=query_pb2.MeasureProjection(
                    measure="gmv", agg=common_pb2.AGG_COUNT), alias="a"),
        ],
        page=query_pb2.Page(limit=99999),
        context=_ctx(),
    )


_FOUR_CODES = {"FIELD_NOT_FOUND", "DUPLICATE_ALIAS", "AGG_NOT_ALLOWED", "LIMIT_EXCEEDS_MAX"}


def test_validate_returns_all_violations_at_once(stub):
    resp = stub.Validate(service_pb2.ValidateRequest(query=_four_problems()))

    assert resp.valid is False
    codes = {v.code for v in resp.violations}
    assert _FOUR_CODES <= codes
    # 每条都带 JSON Pointer
    assert all(v.target.startswith("/") for v in resp.violations)


def test_submit_reports_all_violations_not_just_the_first(stub):
    """与上一条是同一个查询、同一批问题 —— 差别只在走哪个端点。

    「一次报全部问题」列在协议的不变量表里，而 Submit 此前违反它：
    ValidateResponse.violations 早就是 repeated，QueryResponse 却只有单数的
    error。校验器其实已经把全部问题算出来了，是信封装不下、取了 [0] 才丢的。
    直接调 Submit 的人只能修一个、重提、再撞下一个。

    两个实现的校验器给出同一批 violation，这一点由 conformance/ 的跨语言
    用例保证；这条用例管的是【信封有没有把它们带出来】。
    """
    resp, call = stub.Submit.with_call(
        service_pb2.SubmitRequest(query=_four_problems()))

    assert resp.status == service_pb2.QUERY_STATUS_FAILED
    codes = {v.code for v in resp.violations}
    assert _FOUR_CODES <= codes, f"Submit 应当一次报全部，实际: {codes}"
    assert all(v.target.startswith("/") for v in resp.violations)

    # 不变量：只读 error 的老客户端仍然拿得到东西，而且与 violations[0] 是同一条。
    # 两处不一致的话，新旧客户端会看到两个不同的故事。
    assert resp.error == resp.violations[0]

    # trailing metadata 仍然是单数 —— 它是给网关按类别路由用的，不是给人读的
    md = dict(call.trailing_metadata())
    assert md["sqp-error-code"] == resp.error.code
    assert md["sqp-error-category"] == "INVALID_REQUEST"


def test_successful_submit_carries_no_violations(stub):
    """成功的响应里 violations 必须是空的 —— 免得调用方去翻一个恒空的字段。"""
    resp = stub.Submit(service_pb2.SubmitRequest(query=_valid_query()))
    assert resp.status == service_pb2.QUERY_STATUS_SUCCEEDED
    assert list(resp.violations) == []
    assert resp.error.code == ""


def test_explain_says_it_cannot_estimate_rather_than_making_one_up(stub):
    """参考实现给不出成本估算，那就说不出 —— 不是返回 0，更不是编一个。

    这条用例此前是 ``assert resp.estimated_bytes_scanned > 0``，
    钉住的恰恰是服务端写死的那个 4_200_000_000。**一条用例可以把谎话钉牢**：
    只要断言写成「必须大于 0」，那个凭空编出来的数字就永远不会被改掉。

    optional 让「不知道」和「0」分得开 —— 没有它，proto3 标量的默认值
    不上线，两者在 wire 上就是同一个东西。
    """
    resp = stub.Explain(service_pb2.ValidateRequest(query=_valid_query()))
    assert resp.valid is True
    assert resp.HasField("estimated_bytes_scanned") is False
    assert resp.HasField("estimated_elapsed_ms") is False
    # 取值仍然是 0 —— 正因为取值分不出来，才必须靠 presence 分
    assert resp.estimated_bytes_scanned == 0
    assert resp.query_hash.startswith("sha256:")


def test_submit_stats_say_bytes_scanned_is_unknown_not_zero(stub):
    """执行器没量过字节数，信封里就得是「不知道」。

    报 0 的话，下游任何「扫超了就拦」的闸门都会一律放行，
    而且看起来它是在正常工作的。
    """
    resp = stub.Submit(service_pb2.SubmitRequest(query=_valid_query()))
    assert resp.status == service_pb2.QUERY_STATUS_SUCCEEDED
    assert resp.stats.HasField("bytes_scanned") is False
    # elapsed_ms 是真的量出来的，所以它没有 optional，也不该有
    assert resp.stats.elapsed_ms >= 0


def test_get_model_exposes_field_capabilities(stub):
    m = stub.GetModel(service_pb2.GetModelRequest(name="hotel_trade"))
    by_name = {f.name: f for f in m.fields}

    # 同一份声明既是安全边界，也是 UI 契约：前端据此只渲染允许的运算符
    assert sorted(by_name["mobile"].allowed_ops) == ["eq", "in"]
    assert "like" not in by_name["mobile"].allowed_ops
    # 默认拒绝：不可过滤的字段没有任何运算符
    assert list(by_name["audit_note"].allowed_ops) == []
    assert by_name["audit_note"].filterable is False
    # 扩展运算符声明了元数与值类型，校验器与前端才能处理
    assert m.operators[0].name == "x:geo:within"
    assert m.operators[0].arity == 2
    assert m.limits.max_offset == 100000


def test_idempotency_key_dedupes(stub):
    req = service_pb2.SubmitRequest(query=_valid_query(), idempotency_key="k-1")
    a = stub.Submit(req)
    b = stub.Submit(req)
    assert a.query_id == b.query_id, "同一 idempotency key 不应重复发起执行"


def test_query_hash_ignores_non_semantic_fields(stub):
    """context 与 options 不改变结果，因此不参与指纹。"""
    a = stub.Submit(service_pb2.SubmitRequest(query=_valid_query()))

    q2 = _valid_query()
    q2.context.purpose = "a-totally-different-purpose"
    q2.options.wait_ms = 9999
    b = stub.Submit(service_pb2.SubmitRequest(query=q2))

    assert a.query_hash == b.query_hash


def test_cancel(stub):
    resp = stub.Submit(service_pb2.SubmitRequest(query=_valid_query()))
    cancelled = stub.Cancel(service_pb2.CancelRequest(query_id=resp.query_id))
    assert cancelled.status == service_pb2.QUERY_STATUS_CANCELED


def test_watch_streams_the_same_envelope(stub):
    """进度流与 Submit / Get 共用同一个信封 —— 客户端只有一套解析逻辑。"""
    resp = stub.Submit(service_pb2.SubmitRequest(query=_valid_query()))
    updates = list(stub.Watch(service_pb2.GetRequest(query_id=resp.query_id)))
    assert len(updates) == 1
    assert updates[0].status == service_pb2.QUERY_STATUS_SUCCEEDED
    assert [c.name for c in updates[0].result.schema] == ["seller", "gmv"]


# ------------------------------------------------------------------- 控制面


_CLEAN_MODEL = """
{"name": "m", "grain": ["city"],
 "fields": [{"name": "city", "kind": "dimension", "type": "string",
             "selectable": true, "filterable": true, "groupable": true,
             "allowedOps": ["eq"]}]}
"""


def test_lint_model_accepts_a_clean_model(control):
    r = control.LintModel(service_pb2.LintModelRequest(model_json=_CLEAN_MODEL))
    assert r.valid is True
    assert list(r.violations) == []


def test_lint_model_reports_every_problem_at_once(control):
    """与 Validate 同一条不变量：一次报全部，不是首个。

    模型作者是这条路径的用户，让他修一个、重提、再撞下一个，
    正是这个仓库反复批评的挤牙膏。
    """
    doc = """
    {"name": "m", "grain": ["nope", "gmv"],
     "fields": [{"name": "gmv", "kind": "measure", "type": "decimal",
                 "selectable": true, "allowedAggs": ["sum"], "defaultAgg": "sum"}]}
    """
    r = control.LintModel(service_pb2.LintModelRequest(model_json=doc))
    assert r.valid is False
    codes = [v.code for v in r.violations]
    assert "MODEL_GRAIN_FIELD_UNKNOWN" in codes
    assert "MODEL_GRAIN_NOT_A_DIMENSION" in codes
    # target 是**模型内路径**，不是查询的 JSON Pointer——同一个字段两种坐标系
    assert {v.target for v in r.violations} >= {"grain[0]", "grain[1]"}


def test_lint_model_never_throws_on_a_malformed_document(control):
    """契约：**永不抛**。

    读取器对「函数名拼错」这类写法是直接抛异常的——那适合启动期
    （进程起不来，运维立刻知道）。但这条路径的用户是模型作者，
    一个 500 对他毫无帮助。所以那些异常在这里被转成 MODEL_UNPARSEABLE。
    """
    doc = """
    {"name": "m", "fields": [{"name": "x", "kind": "dimension", "type": "string",
                              "expr": {"fn": "nosuchfn", "args": []}}]}
    """
    r = control.LintModel(service_pb2.LintModelRequest(model_json=doc))
    assert r.valid is False
    assert [v.code for v in r.violations] == ["MODEL_UNPARSEABLE"]
    assert r.violations[0].target == "/"


def test_lint_model_survives_json_that_is_not_even_json(control):
    """连 JSON 都不是的输入走同一条路——同样不抛。"""
    r = control.LintModel(service_pb2.LintModelRequest(model_json="{not json"))
    assert r.valid is False
    assert [v.code for v in r.violations] == ["MODEL_UNPARSEABLE"]


def test_lint_model_writes_nothing(control, stub):
    """LintModel 是只读的：lint 一个叫 hotel_trade 的畸形模型之后，
    数据面拿到的仍然是原来那个。"""
    hostile = '{"name": "hotel_trade", "fields": []}'
    control.LintModel(service_pb2.LintModelRequest(model_json=hostile))
    m = stub.GetModel(service_pb2.GetModelRequest(name="hotel_trade"))
    assert len(m.fields) > 0

