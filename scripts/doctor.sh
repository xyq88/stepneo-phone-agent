#!/system/bin/sh
# 手机侧体检：一条命令看清这套系统是否健康
# 用法：sh /data/local/tmp/stepneo-codex/doctor.sh
ROOT=/data/local/tmp/stepneo-codex
DIR=/sdcard/Documents/PhoneAI
jq="$ROOT/bin/jq"
PORT=$(cat "$ROOT/config/ui-port" 2>/dev/null || echo 19080)
PYPORT=$(cat "$ROOT/config/py-port" 2>/dev/null || echo 19085)
PASS=0; WARN=0; FAIL=0
ok()   { echo "  [OK]   $1"; PASS=$((PASS+1)); }
warn() { echo "  [WARN] $1"; WARN=$((WARN+1)); }
bad()  { echo "  [FAIL] $1"; FAIL=$((FAIL+1)); }

echo "===== PhoneAI 体检 $(date '+%m-%d %H:%M:%S') ====="
echo "  版本: $(cat "$ROOT/VERSION" 2>/dev/null || echo '未标记')"

echo "-- 1. UI 守护进程 --"
if printf 'ping\n' | /system/bin/timeout 4 nc -w 3 127.0.0.1 "$PORT" 2>/dev/null | head -n 1 | grep -q '^0$'; then
  # 只数真正的 app_process 进程：启动命令里的 sh -c "...app_process ... PhoneUiDaemon ..."
  # 整行也含关键字，只按子串 grep 会多数一个（假 WARN）
  pid=$(ps -A -o PID,NAME,ARGS 2>/dev/null | awk -v p="PhoneUiDaemon $PORT" '$2=="app_process" && index($0,p) {print $1; exit}')
  n=$(ps -A -o PID,NAME,ARGS 2>/dev/null | awk -v p="PhoneUiDaemon $PORT" '$2=="app_process" && index($0,p) {c++} END{print c+0}')
  ok "在响应，pid=${pid:-?}"
  [ "$n" = 1 ] || warn "守护进程数量=$n（应只有 1 个）"
else
  bad "端口 $PORT 无响应（执行器启动时会自动拉起）"
fi

echo "-- 2. 执行器单实例 --"
n=$(ps -o PID,ARGS 2>/dev/null | grep "[s]dcard-watcher.sh" | grep -v "sh -c" | wc -l | tr -d ' ')
wpid=$(cat "$ROOT/tmp/watcher.pid" 2>/dev/null)
[ "$n" = 1 ] && ok "只有 1 个（pid=${wpid:-?}）" || bad "数量=$n，多实例会重复执行任务"

echo "-- 3. 界面几何 --"
geo=$(printf 'geometry\n' | /system/bin/timeout 4 nc -w 3 127.0.0.1 "$PORT" 2>/dev/null | tail -n +2)
w=$("$jq" -r '.width // 0' <<EOF
$geo
EOF
)
if [ -n "$w" ] && [ "$w" -gt 0 ] 2>/dev/null; then
  ok "图片 $(printf '%s' "$geo" | "$jq" -r '"\(.width)x\(.height)"') / 屏幕 $(printf '%s' "$geo" | "$jq" -r '"\(.screen_width)x\(.screen_height)"')"
else
  bad "取不到 geometry"
fi

echo "-- 4. MCP 工具 --"
tools=$(printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' | /system/bin/timeout 30 "$ROOT/phone-mcp.sh" 2>/dev/null | "$jq" -r '.result.tools | length' 2>/dev/null)
case "$tools" in
  ''|0) bad "tools/list 失败" ;;
  *) ok "可用工具 $tools 个" ;;
esac

echo "-- 5. 通道目录 --"
[ -f "$DIR/cmd.txt" ] && ok "cmd.txt 在" || bad "cmd.txt 缺失"
echo "  [ .. ] 最近状态: $(cat "$DIR/status.txt" 2>/dev/null | head -c 80)"
r=$(ls "$DIR/result" 2>/dev/null | wc -l | tr -d ' ')
e=$(ls "$DIR/error" 2>/dev/null | wc -l | tr -d ' ')
echo "  [ .. ] 存档 result=$r error=$e（上限 50）"
[ "${r:-0}" -le 50 ] && [ "${e:-0}" -le 50 ] || warn "存档超过 50，检查 prune_dir 是否执行"
[ -f "$DIR/README.txt" ] && ok "协议文件 README.txt 在" || warn "README.txt 缺失，新会话引导会失效"

echo "-- 6. 策略配置 --"
echo "  [ .. ] 触摸策略=$(cat "$ROOT/config/touch-cancel-mode" 2>/dev/null || echo 'stop-button(默认)') 卡死阈值=$(cat "$ROOT/config/stall-timeout" 2>/dev/null || echo '150(默认)')s"
[ -f "$ROOT/config/oneshot" ] && warn "处于 oneshot 兜底模式（UI 每次起 JVM，慢）"

echo "-- 7. python 桥 --"
if nc -z -w 1 127.0.0.1 "$PYPORT" 2>/dev/null; then
  ok "worker 在 $PYPORT 监听"
else
  echo "  [ .. ] 未启动（可选功能，不影响现有工具）"
fi

echo "-- 8. 磁盘 --"
echo "  [ .. ] 运行时 $(du -sh "$ROOT" 2>/dev/null | awk '{print $1}')   通道 $(du -sh "$DIR" 2>/dev/null | awk '{print $1}')"
for f in "$ROOT/mcp-events.jsonl" "$ROOT/tmp/sdcard-watcher.log" "$ROOT/tmp/touch-events.log"; do
  sz=$(wc -c < "$f" 2>/dev/null || echo 0)
  [ "${sz:-0}" -gt 2097152 ] && warn "$(basename "$f") 已 $((sz/1024))KB，超 2MB 会在下次启动时轮转"
done
stale=$(ls -d "$ROOT"/tmp/phone-mcp.* 2>/dev/null | wc -l | tr -d ' ')
[ "${stale:-0}" -gt 3 ] && warn "tmp 里有 $stale 个工作目录残留（启动时和每次任务结束后清理 10 分钟以上的）"

echo "----- 结果：OK=$PASS WARN=$WARN FAIL=$FAIL -----"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
