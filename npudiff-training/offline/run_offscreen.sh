#!/usr/bin/env bash
# 离屏生成：从 npudiff 的 Forge/MCP 运行 classpath 调用 1.12.2 世界生成类，不启动 Minecraft。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
JAVA_HOME=${JAVA25_HOME:-/opt/toolchain/jdk-25.0.5.1+2}
JAVAC="$JAVA_HOME/bin/javac"
JAVA="$JAVA_HOME/bin/java"
CP="$(cd "$ROOT/npudiff" && ./gradlew -q --no-daemon printRuntimeClasspath | tail -n 1)"
mkdir -p "$HERE/build"
"$JAVAC" -cp "$CP" -d "$HERE/build" "$HERE/OfflineVanillaGen.java"
exec "$JAVA" \
  --add-opens java.base/java.lang=ALL-UNNAMED \
  --add-opens java.base/java.lang.reflect=ALL-UNNAMED \
  --add-opens java.base/java.util=ALL-UNNAMED \
  --add-opens java.base/java.util.concurrent=ALL-UNNAMED \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --add-opens java.base/sun.nio.ch=ALL-UNNAMED \
  -cp "$CP:$HERE/build" OfflineVanillaGen "$@"
