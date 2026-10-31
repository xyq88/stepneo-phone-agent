#!/system/bin/sh
# 让背屏常驻显示某个点阵：被小跃状态顶掉、或设置被改回时自动恢复。
# 用法: backscreen-keep.sh <preset名>
# 开关: /data/local/tmp/stepneo-codex/config/backscreen-keep（内容=preset名，删掉即停）
ROOT=/data/local/tmp/stepneo-codex
NAME=${1:-btc}
DOT="$ROOT/dots/$NAME.txt"
PID="$ROOT/tmp/backscreen-keep.pid"
B="sh $ROOT/backscreen.sh"

[ -f "$DOT" ] || { echo "no dot: $NAME"; exit 1; }

if [ -f "$PID" ]; then
  OLD=$(cat "$PID" 2>/dev/null)
  case "$OLD" in ''|*[!0-9]*) OLD=0;; esac
  [ "$OLD" -gt 0 ] && kill "$OLD" 2>/dev/null && sleep 0.4
fi
echo $$ > "$PID"
mkdir -p "$ROOT/config"
echo "$NAME" > "$ROOT/config/backscreen-keep"

while [ -f "$ROOT/config/backscreen-keep" ]; do
  st=$(dumpsys display_ext back_screen 2>/dev/null)
  case "$st" in
    *appUsesCustomFrame=true*) : ;;
    *)
      # 只在丢失时重设，避免频繁写设置
      $B on >/dev/null 2>&1
      $B brightness 255 >/dev/null 2>&1
      $B displaymode 1 >/dev/null 2>&1
      $B state agentEvent thinking >/dev/null 2>&1
      $B framefile "$DOT" >/dev/null 2>&1
      ;;
  esac
  sleep 5
done
rm -f "$PID"
