#!/bin/bash
# 一次性下载构建所需工具到 .toolchain/（已被 .gitignore 忽略）
#
#   ./scripts/fetch-toolchain.sh          只下 daemon 需要的（JDK + android-all + r8，约 60MB）
#   ./scripts/fetch-toolchain.sh --apk     连 APK 需要的也下（aapt2 + platform android.jar，多 90MB）
#
# 国内网络默认走清华/阿里镜像。已有系统 JDK 17+ 时会跳过 JDK 下载。
set -e
REPO=$(cd "$(dirname "$0")/.." && pwd)
TC="$REPO/.toolchain"
mkdir -p "$TC"
WANT_APK=0
[ "${1:-}" = "--apk" ] && WANT_APK=1

say() { printf '\033[36m·\033[0m %s\n' "$*"; }

# ---------- JDK ----------
if [ -x "$TC/jdk/Contents/Home/bin/javac" ]; then
  say "JDK 已存在：$TC/jdk"
elif command -v javac >/dev/null 2>&1; then
  say "使用系统 JDK：$(javac -version 2>&1)"
else
  OS=$(uname -s); ARCH=$(uname -m)
  case "$OS-$ARCH" in
    Darwin-arm64)  URL="https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jdk/aarch64/mac/OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.13_9.tar.gz" ;;
    Darwin-x86_64) URL="https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jdk/x64/mac/OpenJDK21U-jdk_x64_mac_hotspot_21.0.13_9.tar.gz" ;;
    Linux-x86_64)  URL="https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jdk/x64/linux/OpenJDK21U-jdk_x64_linux_hotspot_21.0.13_9.tar.gz" ;;
    Linux-aarch64) URL="https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jdk/aarch64/linux/OpenJDK21U-jdk_aarch64_linux_hotspot_21.0.13_9.tar.gz" ;;
    *) echo "未知平台 $OS-$ARCH，请自行安装 JDK 21 后重试"; exit 1 ;;
  esac
  say "下载 JDK 21（约 190MB）…"
  curl -fSL -o "$TC/jdk.tar.gz" "$URL"
  tar xzf "$TC/jdk.tar.gz" -C "$TC"
  mv "$(ls -d "$TC"/jdk-* | head -1)" "$TC/jdk"
  rm -f "$TC/jdk.tar.gz"
  say "JDK 就位：$TC/jdk"
fi

# ---------- daemon 依赖 ----------
[ -f "$TC/android-all.jar" ] || {
  say "下载 android-all（Robolectric 14，编 stub 用）…"
  curl -fSL -o "$TC/android-all.jar" \
    "https://maven.aliyun.com/repository/central/org/robolectric/android-all/14-robolectric-10818077/android-all-14-robolectric-10818077.jar"
}
[ -f "$TC/r8.jar" ] || {
  say "下载 r8（含 D8，用来生成 dex）…"
  curl -fSL -o "$TC/r8.jar" \
    "https://maven.aliyun.com/repository/google/com/android/tools/r8/8.5.35/r8-8.5.35.jar"
}

# ---------- APK 依赖 ----------
if [ "$WANT_APK" = 1 ]; then
  if [ ! -x "$TC/aapt2" ]; then
    OS=$(uname -s); ARCH=$(uname -m)
    case "$OS" in
      Darwin) SUF=osx ;;
      Linux)  SUF=linux ;;
      *) echo "aapt2 不支持 $OS"; exit 1 ;;
    esac
    say "下载 aapt2…"
    curl -fSL -o "$TC/aapt2.jar" \
      "https://dl.google.com/dl/android/maven2/com/android/tools/build/aapt2/8.5.2-11315950/aapt2-8.5.2-11315950-$SUF.jar"
    (cd "$TC" && unzip -o -q aapt2.jar aapt2 && chmod +x aapt2 && rm -f aapt2.jar)
  fi
  if [ ! -f "$TC/android.jar" ]; then
    say "下载 Android 34 平台包（约 70MB）…"
    curl -fSL -o "$TC/platform34.zip" "https://dl.google.com/android/repository/platform-34-ext7_r03.zip"
    unzip -o -q "$TC/platform34.zip" -d "$TC/p34"
    cp "$(ls "$TC"/p34/android-*/android.jar | head -1)" "$TC/android.jar"
    rm -rf "$TC/platform34.zip" "$TC/p34"
  fi
fi

say "完成：$TC"
ls -1 "$TC" | sed 's/^/    /'
