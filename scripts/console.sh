#!/usr/bin/env bash
# 起本地控制台：MySQL 容器 + Java 服务端。
#
# 前端另开一个终端：cd web && npm run dev
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

: "${JAVA_HOME:=${HOME}/.sdkman/candidates/java/21.0.7-amzn}"
export JAVA_HOME
MVN="${MVN:-/opt/homebrew/bin/mvn}"

echo "==> 启动 MySQL 容器"
docker compose -f "${ROOT}/docker/compose.yaml" up -d --wait

echo "==> 构建并安装模块"
"${MVN}" -B -q -f "${ROOT}/java/pom.xml" -DskipTests install

echo "==> 启动控制台服务端 http://127.0.0.1:8090"
# 必须从仓库根目录跑 —— 服务端要按相对路径找 conformance/
cd "${ROOT}"
exec "${MVN}" -B -q -f "${ROOT}/java/console/pom.xml" exec:java
