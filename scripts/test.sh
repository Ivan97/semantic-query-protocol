#!/usr/bin/env bash
# 跑两个实现的全部测试。两者共用 conformance/cases.json，
# 必须对每条用例给出完全相同的 (code, target) 集合。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "=============================================="
echo " Java —— DTO + 校验器 + 一致性套件"
echo "=============================================="
( cd "${ROOT}/java" && mvn -B -q test && echo "  Java: PASS" )

echo
echo "=============================================="
echo " Python —— 校验器 + gRPC + 一致性套件"
echo "=============================================="
( cd "${ROOT}/python" && ./.venv/bin/python -m pytest -q )

echo
echo "两个实现在同一份用例上结果一致。"
