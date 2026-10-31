#!/bin/sh
# 构建常驻 UI 守护进程 jar（PhoneUiDaemon）
#
# 依赖：JDK 17+、r8.jar（含 D8）、android-all.jar（框架 stub）
#       跑一次 ./scripts/fetch-toolchain.sh 就会全部准备好，放在 .toolchain/
# 用法：./build.sh [工具目录]（默认 ../.toolchain）
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/.." && pwd)
TOOLS=${1:-$REPO/.toolchain}

JAVA_HOME=""
for c in "$TOOLS/jdk/Contents/Home" "$TOOLS/jdk" "$TOOLS"/jdk-*/Contents/Home "$TOOLS"/jdk-*; do
  [ -x "$c/bin/javac" ] && { JAVA_HOME="$c"; break; }
done
if [ -z "$JAVA_HOME" ] && javac -version >/dev/null 2>&1; then
  JAVA_HOME=$(dirname "$(dirname "$(command -v javac)")")
fi
[ -n "$JAVA_HOME" ] || { echo "找不到可用的 javac；先跑 scripts/fetch-toolchain.sh" >&2; exit 1; }
JAVAC="$JAVA_HOME/bin/javac"
JAVA="$JAVA_HOME/bin/java"

[ -f "$TOOLS/android-all.jar" ] || { echo "缺 $TOOLS/android-all.jar；先跑 scripts/fetch-toolchain.sh" >&2; exit 1; }
[ -f "$TOOLS/r8.jar" ] || { echo "缺 $TOOLS/r8.jar；先跑 scripts/fetch-toolchain.sh" >&2; exit 1; }

rm -rf "$HERE/build"
mkdir -p "$HERE/build/classes" "$HERE/build/dex"

"$JAVAC" --release 11 -nowarn -classpath "$TOOLS/android-all.jar" \
  -d "$HERE/build/classes" "$HERE/PhoneUiDaemon.java"

"$JAVA" -cp "$TOOLS/r8.jar" com.android.tools.r8.D8 --release --min-api 28 \
  --lib "$TOOLS/android-all.jar" --output "$HERE/build/dex" "$HERE"/build/classes/*.class

rm -f "$HERE/phone-ui-daemon.jar"
(cd "$HERE/build/dex" && zip -q -j "$HERE/phone-ui-daemon.jar" classes.dex)
echo "built: $HERE/phone-ui-daemon.jar"
ls -l "$HERE/phone-ui-daemon.jar"
