#!/usr/bin/env bash
# 跑两个实现的全部测试。两者共用 conformance/ 下的用例：
#   cases.json          规范形式 —— 必须给出完全相同的 (code, target) 集合
#   compact-cases.json  紧凑形式 —— 还必须产出完全相同的脱糖规范形式
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "=============================================="
echo " Java —— DTO + 校验器 + 紧凑绑定 + 一致性套件"
echo "=============================================="
( cd "${ROOT}/java" && mvn -B -q test && echo "  Java: PASS" )

echo
echo "=============================================="
echo " Python —— 校验器 + 紧凑绑定 + gRPC + HTTP 网关"
echo "=============================================="
( cd "${ROOT}/python" && ./.venv/bin/python -m pytest -q )

echo
echo "两个实现在同一份用例上结果一致。"
