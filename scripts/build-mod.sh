#!/usr/bin/env bash
# 用 JDK 25 工具链构建合并后的模组 jar（框架 + 光追本体）。
# JAVA_HOME 必须指向 JDK 25；Java 8 编译工具链从 JAVA8_HOME 读取。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
exec ./gradlew build --no-daemon
