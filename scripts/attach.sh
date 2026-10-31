#!/usr/bin/env bash
# 手机重启后一键恢复：找设备 -> 部署(按需) -> 拉起 daemon -> 拉起悬浮球 -> 体检
#
# 用法:
#   ./attach.sh              # 自动找设备（USB 优先，其次无线调试 mDNS）
#   ./attach.sh --wait 120   # 最多等 120 秒设备出现（开机自启场景）
#   ./attach.sh --no-hud     # 不启动悬浮球
#   PHONE_SERIAL=xxx ./attach.sh
#
# 说明: /data/local/tmp 不会因重启清空，所以正常重启后通常只需要「拉起 daemon」这一步；
#       如果换机/刷机后再跑一次，脚本会自动把 jar/apk/脚本补齐。

set -uo pipefail

ADB="${ADB:-adb}"
ROOT=/data/local/tmp/stepneo-codex
REPO="$(cd "$(dirname "$0")/.." && pwd)"
WAIT_SEC=0
START_HUD=1
QUIET=0

while [ $# -gt 0 ]; do
  case "$1" in
    --wait) WAIT_SEC="${2:-60}"; shift 2 ;;
    --no-hud) START_HUD=0; shift ;;
    --quiet) QUIET=1; shift ;;   # launchd 定时用：没事就一声不吭
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

say()  { [ "${QUIET}" = 1 ] && return 0; printf '%s\n' "$*"; }
die()  {
  # 静默模式也要把错误写出去（launchd 会收进日志），否则出问题完全看不到
  printf '[%s] 错误: %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >&2
  exit 1
}

# launchd 的登录 shell 里 `command -v adb` 可能返回别名，所以这里按常见路径逐个找
if ! command -v "$ADB" >/dev/null 2>&1; then
  for c in /opt/homebrew/bin/adb /usr/local/bin/adb "$HOME/Library/Android/sdk/platform-tools/adb"; do
    [ -x "$c" ] && { ADB="$c"; break; }
  done
fi
command -v "$ADB" >/dev/null 2>&1 || die "找不到 adb（可设 ADB=/path/to/adb）"

# ---------------------------------------------------------------- 找设备
pick_serial() {
  if [ -n "${PHONE_SERIAL:-}" ]; then printf '%s' "$PHONE_SERIAL"; return 0; fi
  "$ADB" devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}'
}

# 无线调试：mDNS 发现端口后 connect（手机和电脑要在同一 Wi-Fi）
try_wireless() {
  command -v "$ADB" >/dev/null 2>&1 || return 1
  local ep
  ep=$("$ADB" mdns services 2>/dev/null | awk '/_adb-tls-connect/ {print $NF; exit}')
  [ -n "$ep" ] || return 1
  say "发现无线调试: $ep"
  "$ADB" connect "$ep" >/dev/null 2>&1 || return 1
  sleep 1
  "$ADB" devices 2>/dev/null | awk -v e="$ep" 'NR>1 && $2=="device" && $1==e {print $1; exit}'
}

SERIAL=$(pick_serial)
if [ -z "$SERIAL" ] && [ "$WAIT_SEC" -gt 0 ]; then
  say "等待设备出现（最多 ${WAIT_SEC}s）…"
  deadline=$(( $(date +%s) + WAIT_SEC ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    SERIAL=$(pick_serial)
    [ -n "$SERIAL" ] && break
    sleep 2
  done
fi
if [ -z "$SERIAL" ]; then
  SERIAL=$(try_wireless)
fi
if [ -n "$SERIAL" ]; then
  "$ADB" devices 2>/dev/null | awk '$2=="device"{print $1}' | grep -qx "$SERIAL" || SERIAL=""
fi
[ -n "$SERIAL" ] || SERIAL=$(try_wireless)
[ -n "$SERIAL" ] || die "没有可用设备：插 USB，或在开发者选项里打开「无线调试」并与本机配对"

say "设备: $SERIAL"
A() { "$ADB" -s "$SERIAL" "$@"; }

# ---------------------------------------------------------------- 按需部署
need_push() { # $1=本地 $2=远端
  [ -f "$1" ] || return 1
  local l r
  l=$(wc -c < "$1" | tr -d ' ')
  r=$(A shell "wc -c < '$2' 2>/dev/null" 2>/dev/null | tr -d ' \r')
  [ "$l" = "$r" ] && return 1
  return 0
}

deploy() {
  say "部署文件到 ${ROOT} …"
  A shell "mkdir -p ${ROOT}/{web,tmp,config,bin}" >/dev/null 2>&1
  [ -f "${REPO}/daemon/phone-ui-daemon.jar" ] && A push "${REPO}/daemon/phone-ui-daemon.jar" "${ROOT}/phone-ui-daemon.jar" >/dev/null
  need_push "${REPO}/mcp/phone-mcp.sh" "${ROOT}/phone-mcp.sh" && A push "${REPO}/mcp/phone-mcp.sh" "${ROOT}/phone-mcp.sh" >/dev/null
  need_push "${REPO}/daemon/web/view.html" "${ROOT}/web/view.html" && A push "${REPO}/daemon/web/view.html" "${ROOT}/web/view.html" >/dev/null
  need_push "${REPO}/scripts/doctor.sh" "${ROOT}/doctor.sh" && A push "${REPO}/scripts/doctor.sh" "${ROOT}/doctor.sh" >/dev/null
  A shell "chmod 700 ${ROOT}/*.sh 2>/dev/null" >/dev/null 2>&1

  # 悬浮球 APK：装了就不动，没装才装
  if [ -f "${REPO}/app/build/phoneai-hud.apk" ]; then
    if ! A shell "pm list packages 2>/dev/null | grep -q com.phoneai.hud"; then
      A push "${REPO}/app/build/phoneai-hud.apk" "${ROOT}/phoneai-hud.apk" >/dev/null
      A install -r "${ROOT}/phoneai-hud.apk" >/dev/null 2>&1 || say "警告: 悬浮球 APK 安装失败（可忽略，不影响 MCP）"
    fi
  fi
}

[ -f "${REPO}/daemon/phone-ui-daemon.jar" ] || say "提示: 本地没有编译好的 jar，跳过部署（只做拉起）"
if [ -f "${REPO}/daemon/phone-ui-daemon.jar" ]; then
  need_push "${REPO}/daemon/phone-ui-daemon.jar" "${ROOT}/phone-ui-daemon.jar" && deploy
fi

# ---------------------------------------------------------------- 拉起 daemon
PORT=$(A shell "cat ${ROOT}/config/ui-port 2>/dev/null || echo 19080" 2>/dev/null | tr -d ' \r')
PORT=${PORT:-19080}

ping_daemon() {
  A shell "printf 'ping\n' | nc -w 2 127.0.0.1 ${PORT} 2>/dev/null | head -n 1" 2>/dev/null | tr -d '\r' | grep -q '^0$'
}

if ping_daemon; then
  say "daemon 已在运行（:${PORT}）"
else
  say "拉起 daemon（:${PORT}）…"
  # 关键：必须把 stdio 全部断开 + 立刻 exit，否则 adb shell 会一直等着这个后台进程，
  # 脚本就卡死在这里（实测 `( ... &) ; echo` 会挂 10s+ 不返回）
  A shell "cd ${ROOT}; setsid sh -c 'CLASSPATH=phone-ui-daemon.jar exec app_process / PhoneUiDaemon ${PORT}' </dev/null >tmp/ui-daemon.log 2>&1 & exit 0" >/dev/null 2>&1
  i=0
  while [ "$i" -lt 20 ]; do
    ping_daemon && break
    sleep 1; i=$((i+1))
  done
  ping_daemon || die "daemon 启动失败，看 ${ROOT}/tmp/ui-daemon.log"
  say "daemon 就绪"
fi

# 顺带把 MCP 脚本执行位补回来（adb push 会丢执行位）
A shell "chmod 700 ${ROOT}/phone-mcp.sh ${ROOT}/doctor.sh 2>/dev/null" >/dev/null 2>&1

# ---------------------------------------------------------------- 拉起悬浮球
if [ "$START_HUD" = 1 ]; then
  if A shell "pm list packages 2>/dev/null | grep -q com.phoneai.hud"; then
    A shell "am start-foreground-service -n com.phoneai.hud/.HudService >/dev/null 2>&1" >/dev/null 2>&1
    say "悬浮球已启动（没有后台屏时它会自动隐藏）"
  else
    say "未安装悬浮球 APK，跳过"
  fi
fi

# ---------------------------------------------------------------- 体检
if [ -f "${REPO}/scripts/doctor.sh" ] && [ "${QUIET}" != 1 ]; then
  say ""
  A shell "sh ${ROOT}/doctor.sh 2>&1 | tail -n 12" 2>/dev/null | sed 's/\r$//'
fi

say ""
say "完成。可以直接用 phone_* 工具了。"
