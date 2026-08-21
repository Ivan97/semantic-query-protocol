#!/usr/bin/env bash
# 跑两个实现的全部测试。两者共用 conformance/ 下的用例：
#   cases.json          规范形式 —— 必须给出完全相同的 (code, target) 集合
#   compact-cases.json  紧凑形式 —— 还必须产出完全相同的脱糖规范形式
#   execution-cases.json 执行 —— 断言【结果集】而不是 SQL 文本，需要 MySQL
#
# execution-cases 需要本地 MySQL：
#   docker compose -f docker/compose.yaml up -d --wait
# 没起容器时这组会【跳过而不是失败】—— 不该让没起容器的人以为代码坏了。
# 但也因此：只看到 PASS 不代表执行用例跑过了，注意看 Skipped 计数。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if docker compose -f "${ROOT}/docker/compose.yaml" ps --status running 2>/dev/null | grep -q sqp-mysql; then
  echo "MySQL 容器在跑 —— 执行用例会真的连库。"
else
  echo "MySQL 容器没起 —— conformance/execution-cases.json 将被跳过。"
  echo "  要跑它们: docker compose -f docker/compose.yaml up -d --wait"
fi
echo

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
