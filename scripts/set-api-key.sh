#!/bin/bash
# 更新手机端 PhoneAI 的模型服务 API key。
# 用法：CMD_API_URL=https://<你的服务>/v1/chat/completions CMD_API_MODEL=<模型名> \
#         ./set-api-key.sh <API_KEY> [--probe]
#       --probe  写入后再跑一次探测任务验证全链路
# 说明：CMD_API_URL / CMD_API_MODEL 不设时用下面的占位默认值，第一步实调会失败（不会写入手机）。
#
# 落点：/data/local/tmp/stepneo-codex/config/opencode-env
#       （被 $ROOT/opencode 启动器 source，注入 CMD_API_KEY 给 opencode.json 里配置的 provider）
set -u
ADB=/opt/homebrew/bin/adb
SERIAL=${SERIAL:-$($ADB devices 2>/dev/null | awk 'NR>1 && $2=="device"{print $1; exit}')}
ROOT=/data/local/tmp/stepneo-codex
ENVF=$ROOT/config/opencode-env
KEY=${1:-}
PROBE=0
API_URL=${CMD_API_URL:-https://api.example.com/v1/chat/completions}
API_MODEL=${CMD_API_MODEL:-your-model-id}
[ "${2:-}" = "--probe" ] && PROBE=1

[ -n "$KEY" ] || { echo "用法: CMD_API_URL=... CMD_API_MODEL=... $0 <API key> [--probe]"; exit 1; }

echo "· 1/4 验证新 key（chat/completions 实调，避免只看 /models 的假 200）"
code=$(curl -s -o /tmp/cc_verify.json -w '%{http_code}' --max-time 40 \
  -X POST "$API_URL" \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d "{\"model\":\"$API_MODEL\",\"messages\":[{\"role\":\"user\",\"content\":\"say ok\"}],\"max_tokens\":5}")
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
