#!/usr/bin/env bash
# 建立 Python 虚拟环境并生成 protobuf 绑定。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

python3 -m venv "${ROOT}/python/.venv"
"${ROOT}/python/.venv/bin/pip" install --quiet --upgrade pip
"${ROOT}/python/.venv/bin/pip" install --quiet grpcio grpcio-tools pytest

bash "${ROOT}/scripts/gen-proto.sh"
echo "环境就绪。运行 scripts/test.sh 执行全部测试。"
