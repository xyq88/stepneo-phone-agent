#!/bin/bash
# PhoneAI 执行器一键拉起（手机重启后用）。在 Mac 上跑：
#   ./phoneai-up.sh          # 拉起 + 体检
# 文件都在 /data/local/tmp（持久分区），重启后无需重新推。
# 注意：不要在手机端 rm tmp/watcher.pid 再拉——会绕过单实例守护造成双执行器。
set -u
ADB=/opt/homebrew/bin/adb
SERIAL=${SERIAL:-$($ADB devices 2>/dev/null | awk 'NR>1 && $2=="device"{print $1; exit}')}
ROOT=/data/local/tmp/stepneo-codex

$ADB -s "$SERIAL" get-state >/dev/null 2>&1 || { echo "!! 设备未连接"; exit 1; }

# 只统计真正的 watcher 脚本进程（排除 nohup 的 sh -c 外壳）
RUNNING=$($ADB -s "$SERIAL" shell \
  "ps -o PID,ARGS 2>/dev/null | grep '[s]dcard-watcher.sh' | grep -v 'sh -c' | wc -l" \
  | tr -d '\r\n ')
if [ "$RUNNING" -ge 1 ] 2>/dev/null; then
  echo "· 执行器已在跑（$RUNNING 个），跳过拉起"
else
  echo "· 拉起执行器（watcher 会自动预热 UI daemon）"
  # 不删 watcher.pid：脚本自身有单实例守护，直接拉即可
  $ADB -s "$SERIAL" shell \
    "setsid sh -c 'nohup sh $ROOT/sdcard-watcher.sh >/dev/null 2>&1' >/dev/null 2>&1 &"
  sleep 5
fi

# 悬浮球 App 的 overlay 授权（重装/重启后仍要确保有；没装就跳过）
$ADB -s "$SERIAL" shell "pm list packages 2>/dev/null | grep -q com.phoneai.hud" >/dev/null 2>&1 && \
  $ADB -s "$SERIAL" shell "cmd appops set com.phoneai.hud SYSTEM_ALERT_WINDOW allow" >/dev/null 2>&1

$ADB -s "$SERIAL" shell "sh $ROOT/doctor.sh 2>&1 | tail -4"
