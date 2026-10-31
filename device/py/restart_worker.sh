#!/bin/bash
# 只重启 OCR worker（不做 pip 安装）。在手机容器里执行：
#   bash /storage/emulated/0/Documents/PhoneAI/py/restart_worker.sh
set -u
BASE=""
for c in /sdcard/Documents/PhoneAI/py /storage/emulated/0/Documents/PhoneAI/py; do
  [ -f "$c/worker.py" ] && BASE="$c" && break
done
[ -n "$BASE" ] || { echo "!! worker.py not found"; exit 1; }
echo "restart worker from $BASE"
pkill -f "PhoneAI/py/worker.py" 2>/dev/null
sleep 1
nohup python3 "$BASE/worker.py" > "$BASE/worker.log" 2>&1 &
sleep 2
python3 - <<'EOF'
import json, socket
try:
    s = socket.create_connection(("127.0.0.1", 19085), 10)
    s.sendall(b'{"cmd":"ping"}\n')
    r = json.loads(s.makefile().readline())
    print("worker OK" if r.get("ok") else "worker abnormal: %s" % r)
except Exception as e:
    print("worker NOT up:", e)
EOF
