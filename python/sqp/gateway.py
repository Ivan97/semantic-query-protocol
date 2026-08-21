"""紧凑绑定的 HTTP 网关。

紧凑形式本质上是一条 URL —— 可分享、可收藏、可在浏览器地址栏里直接改。
只有解析器还不算落地，得真能用 GET 打过来。

仅用标准库实现，不引入 Web 框架：这是参考实现，重点在展示协议怎么落到 HTTP 上，
而不是提供一个生产网关。

端点::

    GET /v1/models                        列出语义模型
    GET /v1/models/{model}                字段能力清单（不含行级安全谓词）
    GET /v1/models/{model}/rows?...       紧凑形式查询
        &echo=canonical                   只返回脱糖后的规范形式，不执行

与 gRPC 绑定的一处关键差异：**HTTP 允许 4xx 带 body**，所以错误信封可以
直接随非 2xx 状态码返回，不必像 gRPC 那样把关键字段挪进 trailing metadata。
"""

from __future__ import annotations

import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from .validator import CompactParser, ModelRegistry
from .validator.errors import ErrorCategory

_JSON = "application/json; charset=utf-8"


def _model_payload(m) -> dict:
    """对外的模型元数据。不含 row_filter —— 那是纯服务端配置。"""
    return {
        "name": m.name,
        "displayName": m.display_name,
        "fields": [
            {
                "name": f.name,
                "kind": f.kind.value,
                "type": f.type.value,
                "displayName": f.display_name,
                "unit": f.unit,
                "selectable": f.selectable,
                "filterable": f.filterable,
                "groupable": f.groupable,
                # 这份 allowedOps 同时是安全边界与 UI 契约：
                # 前端据此只渲染该字段允许的运算符。
                "allowedOps": sorted(f.allowed_ops),
                "allowedAggs": sorted(a.value for a in f.allowed_aggs),
                "defaultAgg": f.default_agg.value if f.default_agg else None,
            }
            for f in m.fields
        ],
        "operators": [
            {"name": o.name, "arity": o.arity,
             "valueTypes": [t.value for t in o.value_types],
             "description": o.description}
            for o in m.operators
        ],
        "limits": {
            "maxSize": m.limits.max_size,
            "maxOffset": m.limits.max_offset,
            "timeoutMs": m.limits.timeout_ms,
            "maxBytesScanned": m.limits.max_bytes_scanned,
        },
    }


class _Handler(BaseHTTPRequestHandler):
    registry: ModelRegistry
    parser: CompactParser
    executor = None

    server_version = "sqp-gateway/1.0"

    def log_message(self, fmt, *args):  # pragma: no cover - 静默
        pass

    # ------------------------------------------------------------- 路由

    def do_GET(self):
        parts = urlsplit(self.path)
        segments = [s for s in parts.path.split("/") if s]

        if segments == ["v1", "models"]:
            return self._json(200, {"models": [_model_payload(m) for m in self.registry.all()]})

        if len(segments) == 3 and segments[:2] == ["v1", "models"]:
            m = self.registry.get(segments[2])
            if m is None:
                return self._error(404, "MODEL_NOT_FOUND", ErrorCategory.INVALID_REQUEST,
                                   f'Unknown model "{segments[2]}".', "model")
            return self._json(200, _model_payload(m))

        if len(segments) == 4 and segments[:2] == ["v1", "models"] and segments[3] == "rows":
            return self._rows(segments[2], parts.query)

        return self._error(404, "NOT_FOUND", ErrorCategory.INVALID_REQUEST,
                           f"No route for {parts.path}", "")

    # ------------------------------------------------------------- 查询

    def _rows(self, model_name: str, query_string: str):
        result = self.parser.parse(model_name, query_string)

        if not result.valid:
            first = result.violations[0]
            body = {
                "error": {
                    "code": first.code,
                    "category": first.category.wire,
                    "message": first.message,
                    "target": first.target,      # 紧凑参数名，不是 JSON Pointer
                    "retryable": first.retryable,
                },
                # 一次报全部问题，而不是首个 —— BI 前端需要一次性标出所有出错的条件
                "violations": [
                    {"code": v.code, "category": v.category.wire,
                     "message": v.message, "target": v.target}
                    for v in result.violations
                ],
            }
            if result.canonical is not None:
                body["canonical"] = result.canonical
            return self._json(first.category.http_status, body)

        # ?echo=canonical —— 让调用方能从紧凑形式平滑升级到规范形式
        if "echo=canonical" in (query_string or ""):
            return self._json(200, {"canonical": result.canonical})

        if self.executor is None:
            return self._json(200, {
                "status": "succeeded",
                "canonical": result.canonical,
                "note": "参考网关未接执行引擎；canonical 即脱糖结果。",
            })

        model = self.registry.get(model_name)
        return self._json(200, self.executor(result.canonical, model))

    # ------------------------------------------------------------- 输出

    def _json(self, status: int, payload: dict):
        raw = json.dumps(payload, ensure_ascii=False, indent=2).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", _JSON)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _error(self, status, code, category, message, target):
        return self._json(status, {"error": {
            "code": code, "category": category.wire,
            "message": message, "target": target, "retryable": category.retryable}})


def serve(registry: ModelRegistry, port: int = 8080, executor=None):
    """启动网关。返回 (server, 实际端口)。"""
    handler = type("Handler", (_Handler,), {
        "registry": registry,
        "parser": CompactParser(registry),
        "executor": staticmethod(executor) if executor else None,
    })
    server = ThreadingHTTPServer(("", port), handler)
    import threading
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, server.server_address[1]


if __name__ == "__main__":  # pragma: no cover
    import sys
    from pathlib import Path
    from .validator import load_model

    model_path = Path(sys.argv[1]) if len(sys.argv) > 1 else \
        Path(__file__).resolve().parents[2] / "conformance" / "model.hotel_trade.json"
    reg = ModelRegistry().register(load_model(model_path))
    srv, port = serve(reg, port=int(sys.argv[2]) if len(sys.argv) > 2 else 8080)
    print(f"SQP compact gateway on http://localhost:{port}  (model: {model_path.name})")
    print(f"  试试: curl 'http://localhost:{port}/v1/models/hotel_trade/rows"
          f"?select=seller_nick,gmv&city=北京&tenant=t&actor=a&purpose=p&echo=canonical'")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
