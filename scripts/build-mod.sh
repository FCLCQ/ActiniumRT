#!/usr/bin/env bash
# 用 JDK 25 工具链构建模组 jar（框架 + 光追本体）。
# JAVA_HOME 必须指向 JDK 25；Java 8 编译工具链从 JAVA8_HOME 读取。
#
# 本地构建默认复用 Gradle daemon：预热后一次增量构建约 4 秒，新起 JVM 约 15 秒。
# 需要一次性干净进程（例如脚本里连跑多次）时加 --no-daemon 参数或设 GRADLE_NO_DAEMON=1。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ARGS=(build)
if [ "${GRADLE_NO_DAEMON:-0}" = "1" ] || [ "${1:-}" = "--no-daemon" ]; then
    ARGS+=(--no-daemon)
fi
exec ./gradlew "${ARGS[@]}"
