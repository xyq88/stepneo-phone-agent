#!/bin/bash
# 一键部署 + 自检。在电脑上跑，避免手工 push / 手工重启导致的双实例、漏推文件。
#
# 用法：
#   ./scripts/deploy.sh             全部部署（脚本 + 守护进程 + 协议文件），并重启执行器
#   ./scripts/deploy.sh --force     有任务在跑时也强制部署（会中断该任务）
#   ./scripts/deploy.sh --check     只跑体检，不改任何东西
#   ADB=/opt/homebrew/bin/adb ./scripts/deploy.sh
#
# 前置：daemon/phone-ui-daemon.jar 要先用 ./daemon/build.sh 构建出来（首次或改了 Java 之后）
set -u
REPO=$(cd "$(dirname "$0")/.." && pwd)
cd "$REPO" || exit 1
ADB=${ADB:-adb}
ROOT=/data/local/tmp/stepneo-codex
DIR=/sdcard/Documents/PhoneAI
FORCE=0
CHECK_ONLY=0
for a in "$@"; do
  case "$a" in
    --force) FORCE=1 ;;
    --check) CHECK_ONLY=1 ;;
    *) echo "未知参数: $a"; exit 2 ;;
  esac
done

say()  { printf '%s\n' "$*"; }
step() { printf '\n\033[1m▶ %s\033[0m\n' "$*"; }
die()  { printf '\033[31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# 多设备（USB+无线同时在线）时固定选一台，避免 "more than one device" 报错
NDEV=$($ADB devices 2>/dev/null | awk '$2=="device"{print $1}' | wc -l | tr -d ' ')
case "$NDEV" in
  ''|0) die "没有连接的设备（先 adb devices）" ;;
esac
if [ "$NDEV" -gt 1 ]; then
  DEVT=$($ADB devices 2>/dev/null | awk '$2=="device"{print $1}' | grep -E '^([0-9]{1,3}\.){3}[0-9]{1,3}:' | head -1)
  [ -n "$DEVT" ] || DEVT=$($ADB devices 2>/dev/null | awk '$2=="device"{print $1}' | head -1)
  ADB="$ADB -s $DEVT"
  say "  · target=$DEVT (online=$NDEV)"
fi

if [ "$CHECK_ONLY" = 1 ]; then
  $ADB shell "sh $ROOT/doctor.sh" || true
  exit 0
fi

st=$($ADB shell "cat $DIR/status.txt 2>/dev/null" | tr -d '\r')
case "$st" in
  running*)
    if [ "$FORCE" != 1 ]; then
      die "有任务正在跑（$st）。部署会中断它；确认要覆盖请加 --force"
    fi
    say "! 强制部署，将中断当前任务"
    ;;
esac

step "1/5 推送文件"
for pair in "mcp/phone-mcp.sh:phone-mcp.sh" "device/sdcard-watcher.sh:sdcard-watcher.sh" "scripts/doctor.sh:doctor.sh"; do
  src=${pair%%:*}; dst=${pair##*:}
  [ -f "$src" ] || die "本地缺少 $src"
  $ADB push "$src" "$ROOT/$dst" >/dev/null 2>&1 || die "推送 $dst 失败"
  say "  · $dst"
done

[ -f daemon/phone-ui-daemon.jar ] || die "缺 daemon/phone-ui-daemon.jar，先跑 ./daemon/build.sh"
$ADB push daemon/phone-ui-daemon.jar "$ROOT/phone-ui-daemon.jar" >/dev/null 2>&1 || die "推送守护进程 jar 失败"
say "  · phone-ui-daemon.jar"

[ -f device/apps.txt ] && { $ADB push device/apps.txt "$DIR/apps.txt" >/dev/null 2>&1; say "  · apps.txt"; }
[ -f device/shortcuts.txt ] && { $ADB push device/shortcuts.txt "$DIR/shortcuts.txt" >/dev/null 2>&1; say "  · shortcuts.txt"; }
for j in backscreen-tool.jar wallpaper-tool.jar; do
  [ -f "extras/$j" ] && { $ADB push "extras/$j" "$ROOT/$j" >/dev/null 2>&1; say "  · $j（StepX 专属，可选）"; }
done
[ -f extras/backscreen.sh ] && { $ADB push extras/backscreen.sh "$ROOT/backscreen.sh" >/dev/null 2>&1; $ADB shell "chmod 700 $ROOT/backscreen.sh" 2>/dev/null; say "  · backscreen.sh"; }
for f in worker.py setup.sh restart_worker.sh; do
  [ -f "device/py/$f" ] || continue
  $ADB shell "mkdir -p $DIR/py" 2>/dev/null
  $ADB push "device/py/$f" "$DIR/py/$f" >/dev/null 2>&1 && say "  · py/$f"
done

$ADB shell "chmod 700 $ROOT/phone-mcp.sh $ROOT/sdcard-watcher.sh $ROOT/doctor.sh" 2>/dev/null

step "2/5 语法检查"
$ADB shell "sh -n $ROOT/phone-mcp.sh && sh -n $ROOT/sdcard-watcher.sh && sh -n $ROOT/doctor.sh" \
  || die "设备端语法检查失败，已中止（旧进程仍在跑）"
say "  · 三个脚本语法 OK"

step "3/5 重启执行器与守护进程"
$ADB shell "for p in \$(ps -o PID,ARGS | grep '[s]dcard-watcher.sh' | awk '{print \$1}'); do kill -9 \$p 2>/dev/null; done" 2>/dev/null
$ADB shell "printf 'quit\n' | nc -w 2 127.0.0.1 19080 >/dev/null 2>&1" 2>/dev/null
sleep 1
$ADB shell "rm -f $ROOT/tmp/watcher.pid" 2>/dev/null
$ADB shell "setsid sh -c 'nohup sh $ROOT/sdcard-watcher.sh >/dev/null 2>&1' >/dev/null 2>&1 &" 2>/dev/null
sleep 4
say "  · 已重启"

step "4/5 版本标记"
mcp_md5=$(md5 -q mcp/phone-mcp.sh 2>/dev/null || md5sum mcp/phone-mcp.sh | cut -d' ' -f1)
wat_md5=$(md5 -q device/sdcard-watcher.sh 2>/dev/null || md5sum device/sdcard-watcher.sh | cut -d' ' -f1)
VER="$(date '+%Y-%m-%d %H:%M') mcp=${mcp_md5:0:8} watcher=${wat_md5:0:8}"
$ADB shell "printf '%s\n' '$VER' > $ROOT/VERSION" 2>/dev/null
say "  · $VER"

step "5/5 校验"
fail=0
for pair in "phone-mcp.sh:$mcp_md5" "sdcard-watcher.sh:$wat_md5"; do
  f=${pair%%:*}; want=${pair##*:}
  got=$($ADB shell "md5sum $ROOT/$f 2>/dev/null | cut -d' ' -f1" | tr -d '\r')
  if [ "$got" = "$want" ]; then say "  ✓ $f 一致"; else say "  ✗ $f 不一致（远端 $got）"; fail=1; fi
done
n=$($ADB shell "ps -o PID,ARGS | grep '[s]dcard-watcher.sh' | grep -v 'sh -c' | wc -l" | tr -d '\r ')
[ "$n" = 1 ] && say "  ✓ 执行器单实例" || { say "  ✗ 执行器数量=$n"; fail=1; }
$ADB shell "printf 'ping\n' | nc -w 2 127.0.0.1 19080 | head -1 | grep -q '^0$'" \
  && say "  ✓ UI 守护在线" || { say "  ✗ UI 守护无响应"; fail=1; }

printf '\n'
$ADB shell "sh $ROOT/doctor.sh" || fail=1
if [ "$fail" = 0 ]; then printf '\n\033[32m部署完成，体检通过\033[0m\n'; else printf '\n\033[31m部署完成，但校验/体检有失败项\033[0m\n'; fi
exit "$fail"
