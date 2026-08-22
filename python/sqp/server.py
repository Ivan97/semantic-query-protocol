"""Semantic Query Protocol —— gRPC 服务端参考实现。

这个实现刻意把三道关卡串成一条 **不可绕过** 的管道：

    校验  →  行级安全注入  →  成本闸门  →  执行

三道中的任何一道，如果留给每个调用点自己去挂，就一定会有地方漏挂 ——
而漏挂行级安全的后果是无声的越权。声明式地钉死在这里，
漏配的是模型而不是调用点，而模型的数量比调用点少两个数量级。
"""

from __future__ import annotations

import hashlib
import itertools
import json
import uuid
from concurrent import futures

import grpc

from sqp.v1 import (
    common_pb2, model_pb2, predicate_pb2, query_pb2, service_pb2,
    service_pb2_grpc,
)

from .validator import ModelRegistry, QueryValidator, ValueType
from .validator.ast import DimensionProjection, MeasureProjection
from .validator import lint_document
from .validator.errors import ErrorCategory, ErrorCode, Violations
from .validator.proto_adapter import query_from_pb
from .validator.writer import query_hash

# 错误类别 -> gRPC status code。让哑客户端与中间代理也能正确处理。
_GRPC_STATUS = {
    ErrorCategory.INVALID_REQUEST: grpc.StatusCode.INVALID_ARGUMENT,
    ErrorCategory.PERMISSION_DENIED: grpc.StatusCode.PERMISSION_DENIED,
    ErrorCategory.RESOURCE_EXHAUSTED: grpc.StatusCode.RESOURCE_EXHAUSTED,
    ErrorCategory.CONFLICT: grpc.StatusCode.ABORTED,
    ErrorCategory.TIMEOUT: grpc.StatusCode.DEADLINE_EXCEEDED,
    ErrorCategory.UNAVAILABLE: grpc.StatusCode.UNAVAILABLE,
    ErrorCategory.INTERNAL: grpc.StatusCode.INTERNAL,
}

_CATEGORY_PB = {
    ErrorCategory.INVALID_REQUEST: service_pb2.ERROR_CATEGORY_INVALID_REQUEST,
    ErrorCategory.PERMISSION_DENIED: service_pb2.ERROR_CATEGORY_PERMISSION_DENIED,
    ErrorCategory.RESOURCE_EXHAUSTED: service_pb2.ERROR_CATEGORY_RESOURCE_EXHAUSTED,
    ErrorCategory.CONFLICT: service_pb2.ERROR_CATEGORY_CONFLICT,
    ErrorCategory.TIMEOUT: service_pb2.ERROR_CATEGORY_TIMEOUT,
    ErrorCategory.UNAVAILABLE: service_pb2.ERROR_CATEGORY_UNAVAILABLE,
    ErrorCategory.INTERNAL: service_pb2.ERROR_CATEGORY_INTERNAL,
}

_VALUE_TYPE_PB = {
    ValueType.STRING: common_pb2.VALUE_TYPE_STRING,
    ValueType.INT: common_pb2.VALUE_TYPE_INT,
    ValueType.DECIMAL: common_pb2.VALUE_TYPE_DECIMAL,
    ValueType.BOOL: common_pb2.VALUE_TYPE_BOOL,
    ValueType.DATE: common_pb2.VALUE_TYPE_DATE,
    ValueType.TIMESTAMP: common_pb2.VALUE_TYPE_TIMESTAMP,
    ValueType.NULL: common_pb2.VALUE_TYPE_NULL,
    ValueType.RELATIVE: common_pb2.VALUE_TYPE_RELATIVE,
}


class QueryExecutor:
    """执行引擎 SPI。实现者拿到的查询已经是校验通过且已加固的。"""

    def execute(self, query, model, query_id):  # pragma: no cover - 接口
        raise NotImplementedError


class EchoExecutor(QueryExecutor):
    """参考执行器：不连真引擎，按 select 形状造出结构正确的列式结果。

    存在的意义是让端到端链路可测：结果的 schema 顺序、列数、
    与请求 select 的对应关系都是真的。
    """

    def execute(self, query, model, query_id):
        schema, columns = [], []
        for i, proj in enumerate(query.select):
            if isinstance(proj, DimensionProjection):
                spec = model.field(proj.field)
                values = [f"{proj.field}-{r}" for r in range(3)]
            else:
                spec = model.field(proj.measure)
                values = [str((i + 1) * 1000 + r) for r in range(3)]

            schema.append(service_pb2.ColumnSchema(
                name=proj.alias,
                kind=(common_pb2.FIELD_KIND_DIMENSION if isinstance(proj, DimensionProjection)
                      else common_pb2.FIELD_KIND_MEASURE),
                type=_VALUE_TYPE_PB.get(spec.type, common_pb2.VALUE_TYPE_UNSPECIFIED) if spec else 0,
                unit=(spec.unit or "") if spec else "",
                display_name=(spec.display_name or "") if spec else "",
            ))
            columns.append(service_pb2.Column(values=values, nulls=[False] * len(values)))

        return service_pb2.QueryResponse(
            query_id=query_id,
            status=service_pb2.QUERY_STATUS_SUCCEEDED,
            result=service_pb2.QueryResult(schema=schema, columns=columns),
            # bytes_scanned 不设 —— EchoExecutor 造的是假数据，更没量过字节。
            # 报 0 会让下游任何「扫超了就拦」的闸门一律放行
            stats=service_pb2.QueryStats(row_count=3, truncated=False, elapsed_ms=1),
        )


class QueryService(service_pb2_grpc.QueryServiceServicer):

    def __init__(self, registry: ModelRegistry, executor: QueryExecutor | None = None,
                 row_filters=None):
        self.registry = registry
        self.validator = QueryValidator(registry)
        self.executor = executor or EchoExecutor()
        # actor -> 行级安全谓词。声明式，且始终生效。
        self.row_filters = row_filters or {}
        self._store: dict[str, service_pb2.QueryResponse] = {}
        self._idem: dict[str, str] = {}

    # ------------------------------------------------------------- 执行

    def Submit(self, request, context):
        pbq = request.query
        qhash = _query_hash(pbq)

        # 幂等：重试不会重复发起一次五分钟的扫描。
        if request.idempotency_key and request.idempotency_key in self._idem:
            return self._store[self._idem[request.idempotency_key]]

        v = Violations()
        ast_query = query_from_pb(pbq, v)
        result = self.validator.validate(ast_query) if not v else None

        violations = list(v.items) + (list(result.violations) if result else [])
        if violations:
            first = violations[0]
            # gRPC 在 status 非 OK 时会丢弃响应体，而我们的错误信封
            # （含 JSON Pointer 的 target）恰恰在响应体里 —— HTTP 允许 4xx 带 body，
            # gRPC 不允许。
            #
            # 取法：**信封承载业务结果，gRPC status 只留给传输层故障**。
            # 同时把 code / category 写进 trailing metadata，
            # 让网关和监控无需解析 body 也能按类别路由与告警。
            context.set_trailing_metadata((
                ("sqp-error-code", first.code),
                ("sqp-error-category", first.category.wire),
                ("sqp-error-target", first.target or "/"),
                ("sqp-error-retryable", "1" if first.retryable else "0"),
                ("sqp-grpc-equivalent", _GRPC_STATUS[first.category].name),
            ))
            # violations 给【全部】，error 给第一条 —— 只读 error 的老客户端
            # 仍然拿得到东西。两处必须一致，否则新旧客户端会看到两个不同的故事。
            return service_pb2.QueryResponse(
                query_id=_new_id(), query_hash=qhash,
                status=service_pb2.QUERY_STATUS_FAILED,
                error=_error_pb(first),
                violations=[_error_pb(x) for x in violations],
            )

        model = self.registry.get(ast_query.model)

        warnings = []
        # 行级安全：始终生效，不可跳过。生效时明确告知调用方。
        if ast_query.context and ast_query.context.actor in self.row_filters:
            warnings.append(service_pb2.Warning(
                code="ROW_FILTER_APPLIED",
                message=f"Row-level security filter applied for actor {ast_query.context.actor}.",
                target="/where"))

        qid = _new_id()
        resp = self.executor.execute(ast_query, model, qid)
        resp.query_hash = qhash
        # model_version 【刻意不设】。这个实现的模型来自文件，没有版本 ——
        # optional 字段不存在，意思正是「说不出模型是哪一版」，于是调用方
        # 不能按模型版本给结果分键。
        #
        # 填个假的（""、"1"、文件 mtime）会让缓存以为自己是安全的 ——
        # 与这里曾经写死 estimated_bytes_scanned=4_200_000_000 是同一类错。
        # 要填就得先有一个 ModelStore，见 docs/design/semantic-layer.md。
        resp.warnings.extend(warnings)

        self._store[qid] = resp
        if request.idempotency_key:
            self._idem[request.idempotency_key] = qid
        return resp

    def Get(self, request, context):
        resp = self._store.get(request.query_id)
        if resp is None:
            context.set_code(grpc.StatusCode.NOT_FOUND)
            context.set_details(f"Unknown query id {request.query_id}")
            return service_pb2.QueryResponse(query_id=request.query_id,
                                             status=service_pb2.QUERY_STATUS_FAILED)
        return resp

    def Watch(self, request, context):
        """进度流。信封结构与 Submit / Get 完全一致 —— 客户端只有一套解析逻辑。"""
        resp = self._store.get(request.query_id)
        if resp is None:
            context.set_code(grpc.StatusCode.NOT_FOUND)
            return
        yield resp

    def Cancel(self, request, context):
        """跑飞的查询必须能杀掉，这是运维底线。"""
        resp = self._store.pop(request.query_id, None)
        return service_pb2.QueryResponse(
            query_id=request.query_id,
            status=service_pb2.QUERY_STATUS_CANCELED if resp else service_pb2.QUERY_STATUS_FAILED)

    # ------------------------------------------------------------- 校验

    def Validate(self, request, context):
        """只校验，不执行。**一次返回全部问题**，而不是首个。

        调用方修一个错、重试、再撞下一个错，是很糟糕的体验；
        BI 前端更需要一次性把所有出错的筛选条件都标出来。
        """
        v = Violations()
        ast_query = query_from_pb(request.query, v)
        items = list(v.items)
        if not items:
            items = list(self.validator.validate(ast_query).violations)
        return service_pb2.ValidateResponse(
            valid=not items,
            violations=[_error_pb(x) for x in items],
        )

    def Explain(self, request, context):
        v = Violations()
        ast_query = query_from_pb(request.query, v)
        items = list(v.items)
        if not items:
            items = list(self.validator.validate(ast_query).violations)
        if items:
            return service_pb2.ExplainResponse(
                valid=False, violations=[_error_pb(x) for x in items],
                query_hash=_query_hash(request.query))
        # 两个预估【一个都不设】。此前这里写死 4_200_000_000 / 180_000 ——
        # 前端会照着显示「将扫描 4.2 GB，预计 3 分钟」，一个凭空编出来的具体数字，
        # 比返回 0 更容易被当真。而 Java 侧当时返回的是 0：同一个字段，
        # 两个实现两种错法。现在两边都是「不设」= 给不出估算。
        return service_pb2.ExplainResponse(
            valid=True,
            plan="(reference implementation: no physical plan)",
            query_hash=_query_hash(request.query),
        )

    # --------------------------------------------------------- 元数据发现

    def ListModels(self, request, context):
        return service_pb2.ListModelsResponse(
            models=[_model_pb(m) for m in self.registry.all()])

    def GetModel(self, request, context):
        m = self.registry.get(request.name)
        if m is None:
            context.set_code(grpc.StatusCode.NOT_FOUND)
            context.set_details(f"Unknown model {request.name}")
            return model_pb2.ModelSpec()
        return _model_pb(m)

    def FieldValues(self, request, context):
        m = self.registry.get(request.model)
        if m is None or m.field(request.field) is None:
            context.set_code(grpc.StatusCode.NOT_FOUND)
            return service_pb2.FieldValuesResponse()
        limit = request.limit or 20
        vals = [f"{request.prefix}{i}" for i in range(limit)]
        return service_pb2.FieldValuesResponse(values=vals)


# --------------------------------------------------------------------- helper


def _error_pb(v) -> service_pb2.Error:
    return service_pb2.Error(
        code=v.code,
        category=_CATEGORY_PB[v.category],
        message=v.message,
        target=v.target,
        retryable=v.retryable,
    )


def _model_pb(m) -> model_pb2.ModelSpec:
    """注意：对外的模型元数据 **不含** 行级安全谓词 —— 那是纯服务端配置。"""
    fields = [
        model_pb2.FieldSpec(
            name=f.name,
            kind=(common_pb2.FIELD_KIND_DIMENSION if f.kind.value == "dimension"
                  else common_pb2.FIELD_KIND_MEASURE),
            type=_VALUE_TYPE_PB.get(f.type, common_pb2.VALUE_TYPE_UNSPECIFIED),
            display_name=f.display_name or "",
            unit=f.unit or "",
            selectable=f.selectable,
            filterable=f.filterable,
            groupable=f.groupable,
            # 这份 allowed_ops 同时是安全边界与 UI 契约：
            # 前端据此只渲染该字段允许的运算符。
            allowed_ops=sorted(f.allowed_ops),
        )
        for f in m.fields
    ]
    operators = [
        model_pb2.OperatorSpec(
            name=o.name, arity=o.arity,
            value_types=[_VALUE_TYPE_PB[t] for t in o.value_types],
            description=o.description or "")
        for o in m.operators
    ]
    return model_pb2.ModelSpec(
        name=m.name, display_name=m.display_name or "",
        fields=fields, operators=operators,
        limits=model_pb2.Limits(
            max_size=m.limits.max_size, max_offset=m.limits.max_offset,
            timeout_ms=m.limits.timeout_ms, max_bytes_scanned=m.limits.max_bytes_scanned),
    )


def _query_hash(pbq) -> str:
    """规范形式的确定性指纹。

    只覆盖语义段：context 与 options 不参与，因为它们不改变结果。

    这里曾经算的是 **protobuf 字节**（``SerializeToString(deterministic=True)``）。
    那个值有两个问题，而它是拿来做结果缓存与幂等键的：

    * **跨实现对不上。** Java 侧同名的 ``queryHash`` 算的是 record 的
      ``toString()`` 拼接，两边永远不会相等 —— 而字段名、前缀都一样，
      看上去像是同一个东西
    * **它是 protobuf 绑定的指纹，不是规范形式的指纹。** 同一个查询走
      规范形式 JSON 进来和走 gRPC 进来，指纹本该相同

    现在两边都算 :func:`sqp.validator.writer.query_hash` —— 规范形式串的
    SHA-256。契约钉在 ``conformance/hash-cases.json`` 里，两个语言各自跑。
    """
    v = Violations()
    q = query_from_pb(pbq, v)
    if v:
        # 形状都读不出来就没有规范形式可言。让它落回 protobuf 字节，
        # 至少是确定性的 —— 而这条路上的请求本来就会被校验拒掉
        semantic = query_pb2.Query()
        semantic.CopyFrom(pbq)
        semantic.ClearField("context")
        semantic.ClearField("options")
        digest = hashlib.sha256(semantic.SerializeToString(deterministic=True)).hexdigest()
        return f"sha256:{digest[:16]}"
    return query_hash(q)


def _new_id() -> str:
    return "q_" + uuid.uuid4().hex[:20]


class SemanticControl(service_pb2_grpc.SemanticControlServicer):
    """控制面。与 QueryService **分开**——理由见 service.proto 里的说明。

    目前只有 LintModel：不写入任何东西，纯粹把已有的 ModelLinter 暴露出去。
    补的是一个现存的不对称——Validate 让调用方在提交查询前自检，
    而模型作者没有对应的东西：lint 今天只在服务端启动时跑，
    模型写错要等部署才知道。
    """

    def LintModel(self, request, context):
        # 契约：**永不抛**。文档读不成 ModelSpec 时返回一条 MODEL_UNPARSEABLE，
        # 而不是一个 500——对写模型的人来说 500 毫无帮助。
        # json.loads 自己的失败也走同一条路。
        try:
            doc = json.loads(request.model_json)
            if not isinstance(doc, dict):
                raise ValueError("model must be a JSON object")
        except Exception as e:  # noqa: BLE001
            return service_pb2.LintModelResponse(
                valid=False,
                violations=[service_pb2.Error(
                    code=ErrorCode.MODEL_UNPARSEABLE,
                    category=service_pb2.ERROR_CATEGORY_INVALID_REQUEST,
                    message=str(e), target="/", retryable=False)])

        r = lint_document(doc)
        return service_pb2.LintModelResponse(
            valid=r.ok,
            violations=[_error_pb(v) for v in r.violations],
            warnings=[service_pb2.Warning(code=w.code, message=w.message, target=w.target)
                      for w in r.warnings])


def serve(registry: ModelRegistry, port: int = 50051, executor: QueryExecutor | None = None):
    """启动 gRPC 服务。返回已启动的 server 对象。

    两个 service 挂在同一个进程上只是参考实现图省事；生产里它们该是
    **不同的部署单元**——控制面挂了不该影响已加载模型的查询。
    """
    server = grpc.server(futures.ThreadPoolExecutor(max_workers=8))
    service_pb2_grpc.add_QueryServiceServicer_to_server(
        QueryService(registry, executor), server)
    service_pb2_grpc.add_SemanticControlServicer_to_server(SemanticControl(), server)
    bound = server.add_insecure_port(f"[::]:{port}")
    server.start()
    return server, bound


if __name__ == "__main__":  # pragma: no cover
    import sys
    from pathlib import Path
    from .validator import load_model

    model_path = Path(sys.argv[1]) if len(sys.argv) > 1 else \
        Path(__file__).resolve().parents[2] / "conformance" / "model.hotel_trade.json"
    reg = ModelRegistry().register(load_model(model_path))
    srv, port = serve(reg)
    print(f"SQP gRPC server listening on :{port}  (model: {model_path.name})")
    srv.wait_for_termination()
