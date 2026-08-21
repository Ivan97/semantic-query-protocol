#!/usr/bin/env bash
# 建立 Python 虚拟环境并生成 protobuf 绑定。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

python3 -m venv "${ROOT}/python/.venv"
"${ROOT}/python/.venv/bin/pip" install --quiet --upgrade pip
# jsonschema 是 tests/test_schema.py 需要的 —— 它让 schema/ 下的 JSON Schema
# 成为可执行契约。漏掉它的后果是全新克隆跑 test.sh 直接收集失败，
# 而不是某条测试红：新人会以为仓库是坏的
"${ROOT}/python/.venv/bin/pip" install --quiet grpcio grpcio-tools pytest jsonschema

bash "${ROOT}/scripts/gen-proto.sh"
echo "环境就绪。运行 scripts/test.sh 执行全部测试。"
