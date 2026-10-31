#!/bin/bash
# 更新手机端 PhoneAI 的 Provider API key。
# 用法：./set-api-key.sh user_xxxxxxxx
#       ./set-api-key.sh user_xxxxxxxx --probe   # 写入后再跑一次探测任务验证全链路
#
# 落点：/data/local/tmp/stepneo-codex/config/opencode-env
#       （被 $ROOT/opencode 启动器 source，注入 CMD_API_KEY 给 opencode.json 的 provider）
set -u
ADB=/opt/homebrew/bin/adb
SERIAL=${SERIAL:-YOUR_DEVICE_SERIAL}
ROOT=/data/local/tmp/stepneo-codex
ENVF=$ROOT/config/opencode-env
KEY=${1:-}
PROBE=0
[ "${2:-}" = "--probe" ] && PROBE=1

[ -n "$KEY" ] || { echo "用法: $0 <新API key> [--probe]"; exit 1; }
case "$KEY" in user_*|sk-*) ;; *) echo "!! key 形态可疑（通常 user_ 或 sk- 开头）"; exit 1;; esac

echo "· 1/4 验证新 key（chat/completions 实调，避免只看 /models 的假 200）"
code=$(curl -s -o /tmp/cc_verify.json -w '%{http_code}' --max-time 40 \
  -X POST https://api.example.com/provider/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"model":"your-model-id","messages":[{"role":"user","content":"say ok"}],"max_tokens":5}')
if [ "$code" != "200" ]; then
  echo "   ✗ HTTP $code"; head -c 300 /tmp/cc_verify.json; echo
  echo "   未写入手机，配置保持原样。"
  exit 1
fi
echo "   ✓ 200"

echo "· 2/4 写入手机 $ENVF"
BODY=$(printf '%s\n' \
  '# Provider API key' \
  '# Used by opencode.json -> provider options.apiKey = {env:CMD_API_KEY}' \
  "export CMD_API_KEY=$KEY")
B64=$(printf '%s' "$BODY" | base64 | tr -d '\n')
$ADB -s "$SERIAL" shell "echo '$B64' | base64 -d > $ENVF; chmod 600 $ENVF" || {
  echo "   ✗ 写入失败"; exit 1; }
got=$($ADB -s "$SERIAL" shell "grep -c 'export CMD_API_KEY=' $ENVF" | tr -d '\r\n ')
[ "$got" = "1" ] && echo "   ✓ 已写入" || { echo "   ✗ 校验失败"; exit 1; }

echo "· 3/4 手机侧确认 opencode 能读到（不回显 key）"
$ADB -s "$SERIAL" shell "sh -c '. $ENVF; [ -n \"\$CMD_API_KEY\" ] && echo \"   ✓ CMD_API_KEY 长度=\${#CMD_API_KEY}\"'"

if [ "$PROBE" = 1 ]; then
  echo "· 4/4 跑探测任务（计算器 7+8）"
  $ADB -s "$SERIAL" shell "rm -f $ROOT/tmp/last-body.hash $ROOT/tmp/last-ui.ver"
  PB64=$(base64 -i /tmp/phoneai/task-probe.txt | tr -d '\n')
  $ADB -s "$SERIAL" shell "echo '$PB64' | base64 -d > /sdcard/Documents/PhoneAI/cmd.txt"
  for i in $(seq 1 20); do
    sleep 5
    st=$($ADB -s "$SERIAL" shell 'cat /sdcard/Documents/PhoneAI/status.txt' | tr -d '\r')
    case "$st" in completed*|failed*) echo "   → $st"; break;; esac
  done
else
  echo "· 4/4 跳过探测（加 --probe 可跑）"
fi
