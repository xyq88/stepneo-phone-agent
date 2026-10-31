#!/bin/bash
# 手机 Linux 容器一键初始化 python 桥（无需 root）：
#   pip 装 RapidOCR + Pillow → 重启 worker → 冒烟自检（ping + OCR 一张测试图）
# 在容器里（ClawX 终端 / OpenClaw 会话）执行：
#   bash /storage/emulated/0/Documents/PhoneAI/py/setup.sh
# 幂等：重复跑没问题。
set -u
PY=python3
CAND="/sdcard/Documents/PhoneAI/py /storage/emulated/0/Documents/PhoneAI/py"
BASE=""
for c in $CAND; do
  [ -f "$c/worker.py" ] && BASE="$c" && break
done
[ -n "$BASE" ] || { echo "!! 找不到 worker.py，确认 /sdcard 或 /storage/emulated/0 下有 Documents/PhoneAI/py/"; exit 1; }
echo "== base = $BASE"

echo "== [1/3] pip 安装 RapidOCR + Pillow（--user，无需 root） ="
$PY -m pip --version >/dev/null 2>&1 || { echo "!! 容器里没有 pip（pip3 install 也无法进行）"; exit 1; }
if ! $PY -c "import rapidocr_onnxruntime" 2>/dev/null; then
  $PY -m pip install --user -q rapidocr-onnxruntime \
    || $PY -m pip install --user -q --break-system-packages rapidocr-onnxruntime \
    || { echo "!! rapidocr 安装失败（网络或架构问题），看上方报错"; exit 1; }
else
  echo "  rapidocr 已装，跳过"
fi
$PY -c "import PIL" 2>/dev/null \
  || $PY -m pip install --user -q pillow \
  || $PY -m pip install --user -q --break-system-packages pillow
echo "  依赖就绪"

echo "== [2/3] 重启 worker（加载新版代码） ="
pkill -f "PhoneAI/py/worker.py" 2>/dev/null
pkill -f "worker\.py" 2>/dev/null
sleep 1
nohup $PY "$BASE/worker.py" > "$BASE/worker.log" 2>&1 &
sleep 2

echo "== [3/3] 冒烟自检（ping + OCR 测试图） ="
$PY - "$BASE" <<'EOF'
import json, socket, sys, os
base = sys.argv[1]

def ask(req, timeout=90):
    s = socket.create_connection(("127.0.0.1", 19085), timeout)
    s.sendall((json.dumps(req) + "\n").encode())
    r = json.loads(s.makefile().readline())
    s.close()
    return r

p = ask({"cmd": "ping"}, 10)
c = p.get("caps", {})
print("python  :", c.get("python"))
print("rapidocr:", c.get("rapidocr"))
print("pillow  :", c.get("pillow"))
print("sdcard  :", c.get("sdcard_view"))
try:
    from PIL import Image, ImageDraw
    d = os.path.join(base, "in")
    os.makedirs(d, exist_ok=True)
    fp = os.path.join(d, "smoke.png")
    im = Image.new("RGB", (480, 120), "white")
    ImageDraw.Draw(im).text((20, 45), "PhoneAI-OCR-2026", fill="black")
    im.save(fp)
    r = ask({"cmd": "ocr", "path": fp})
    print("engine  :", r.get("engine"))
    print("ocr text:", repr((r.get("text") or "")[:60]))
    print("=>", "OK" if r.get("ok") and "PhoneAI" in (r.get("text") or "") else "WARN: 冒烟异常，把上面输出发给 AI")
except Exception as e:
    print("smoke failed:", e)
EOF
echo "== 完成。回 Mac/电脑侧跑 phone_ocr 或 phone_ui 验证 =="
