#!/usr/bin/env bash
# 由 .proto 重新生成 Python 绑定。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PY="${ROOT}/python/.venv/bin/python"

[ -x "$PY" ] || { echo "缺少 venv，请先运行 scripts/setup.sh"; exit 1; }

"$PY" -m grpc_tools.protoc \
  -I "${ROOT}/proto" \
  --python_out="${ROOT}/python" \
  --pyi_out="${ROOT}/python" \
  --grpc_python_out="${ROOT}/python" \
  "${ROOT}"/proto/sqp/v1/*.proto

touch "${ROOT}/python/sqp/__init__.py" "${ROOT}/python/sqp/v1/__init__.py"
echo "protobuf 绑定已生成到 python/sqp/v1/"
