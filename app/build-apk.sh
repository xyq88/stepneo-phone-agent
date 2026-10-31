#!/bin/bash
# 构建 PhoneAI 后台屏悬浮球 APK（不依赖 Android SDK，只用 aapt2 + d8 + jarsigner）
set -e
cd "$(dirname "$0")"

REPO=$(cd "$(dirname "$0")/.." && pwd)
TC="$REPO/.toolchain"

# 工具链默认取 .toolchain/（scripts/fetch-toolchain.sh --apk 会准备好），也可用环境变量覆盖
DEF_JDK=""
for c in "$TC/jdk/Contents/Home" "$TC/jdk" "$TC"/jdk-*/Contents/Home "$TC"/jdk-*; do
  [ -x "$c/bin/javac" ] && { DEF_JDK="$c"; break; }
done
if [ -z "$DEF_JDK" ] && javac -version >/dev/null 2>&1; then
  DEF_JDK=$(dirname "$(dirname "$(command -v javac)")")
fi
JDK=${JDK:-$DEF_JDK}
AAPT2=${AAPT2:-$TC/aapt2}
R8=${R8:-$TC/r8.jar}
ANDROID_JAR=${ANDROID_JAR:-$TC/android.jar}
OUT=${OUT:-build}
KS=phoneai.keystore

[ -n "$JDK" ] && [ -x "$JDK/bin/javac" ] || { echo "缺 JDK；先跑 scripts/fetch-toolchain.sh"; exit 1; }
[ -x "$AAPT2" ] || { echo "缺 aapt2：$AAPT2（先跑 scripts/fetch-toolchain.sh --apk）"; exit 1; }
[ -f "$R8" ] || { echo "缺 r8.jar：$R8（先跑 scripts/fetch-toolchain.sh）"; exit 1; }
[ -f "$ANDROID_JAR" ] || { echo "缺 android.jar：$ANDROID_JAR（先跑 scripts/fetch-toolchain.sh --apk）"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

echo "[1/5] javac"
"$JDK/bin/javac" --release 11 -nowarn -classpath "$ANDROID_JAR" -d "$OUT/classes" \
    $(find src -name '*.java')

echo "[2/5] d8"
"$JDK/bin/java" -cp "$R8" com.android.tools.r8.D8 --release --min-api 26 \
    --lib "$ANDROID_JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "[3/5] aapt2 link"
"$AAPT2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --min-sdk-version 26 --target-sdk-version 28

echo "[4/5] 打 dex"
(cd "$OUT/dex" && zip -q -u "../base.apk" classes.dex)

echo "[5/5] 签名 (v1)"
if [ ! -f "$KS" ]; then
    "$JDK/bin/keytool" -genkeypair -keystore "$KS" -alias phoneai -storepass phoneai \
        -keypass phoneai -dname "CN=PhoneAI, O=PhoneAI, C=CN" -keyalg RSA -keysize 2048 \
        -validity 10000 >/dev/null 2>&1
fi
cp "$OUT/base.apk" "$OUT/phoneai-hud.apk"
"$JDK/bin/jarsigner" -keystore "$KS" -storepass phoneai -keypass phoneai \
    -sigalg SHA256withRSA -digestalg SHA-256 "$OUT/phoneai-hud.apk" phoneai >/dev/null

ls -lh "$OUT/phoneai-hud.apk"
echo "OK: $OUT/phoneai-hud.apk"
