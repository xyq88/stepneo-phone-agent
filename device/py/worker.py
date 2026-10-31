#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PhoneAI python bridge —— 在手机的 Linux 容器里运行，供 Android 侧的 MCP 调用。

启动（在 Linux 里、只需一次）：
    mkdir -p /sdcard/Documents/PhoneAI/py
    nohup python3 /sdcard/Documents/PhoneAI/py/worker.py \
        > /sdcard/Documents/PhoneAI/py/worker.log 2>&1 &

如果容器里看不到 /sdcard，就把路径换成 /storage/emulated/0/Documents/PhoneAI/py/worker.py

协议：TCP 127.0.0.1:19085，一行一个 JSON 请求，回一行 JSON。
    {"cmd":"ping"}
    {"cmd":"ocr","path":"/sdcard/.../a.png","lang":"chi_sim+eng"}
    {"cmd":"crop","path":"...","box":[x,y,w,h],"out":"..."}
    {"cmd":"diff","a":"...","b":"..."}
    {"cmd":"fileinfo","path":"..."}

只做白名单里的操作，不提供任意代码执行。
"""
import base64
import json
import os
import shutil
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading

PORT = int(os.environ.get("PHONE_PY_PORT", "19085"))
HOST = "127.0.0.1"
MAXLINE = 32 << 20

# 容器里 /sdcard 可能指向 tmpfs，真实存储在下面这些位置之一
PATH_ROOTS = ["", "/storage/emulated/0", "/sdcard", "/mnt/openclaw/rootfs"]


def resolve(path):
    """把 Android 侧传来的路径映射成容器里真实可读的路径。"""
    if not path:
        return None
    if os.path.exists(path):
        return path
    tail = path
    for prefix in ("/sdcard/", "/storage/emulated/0/", "/mnt/openclaw/rootfs/"):
        if path.startswith(prefix):
            tail = path[len(prefix):]
            break
    for root in PATH_ROOTS:
        cand = os.path.join(root, tail) if root else "/" + tail
        if os.path.exists(cand):
            return cand
    return None


def caps():
    info = {
        "python": sys.version.split()[0],
        "executable": sys.executable,
        "pillow": None,
        "rapidocr": None,
        "tesseract": shutil.which("tesseract"),
        "tesseract_langs": [],
        "sdcard_view": {},
    }
    try:
        import PIL  # noqa: F401
        info["pillow"] = getattr(PIL, "__version__", "yes")
    except Exception:
        pass
    try:
        import rapidocr_onnxruntime  # noqa: F401
        info["rapidocr"] = getattr(rapidocr_onnxruntime, "__version__", "installed")
    except Exception:
        pass
    for p in ("/sdcard/Documents/PhoneAI", "/storage/emulated/0/Documents/PhoneAI"):
        info["sdcard_view"][p] = os.path.isdir(p)
    if info["tesseract"]:
        try:
            out = subprocess.run([info["tesseract"], "--list-langs"],
                                 capture_output=True, text=True, timeout=10)
            info["tesseract_langs"] = [l for l in out.stdout.splitlines()[1:] if l.strip()]
        except Exception:
            pass
    return info


# RapidOCR（pip 免 root 安装）：懒加载 + 线程安全；False 表示已试过、不可用
_rapid = None
_rapid_lock = threading.Lock()
_warmed = False


def get_rapid():
    global _rapid
    if _rapid is not None:
        return _rapid or None
    with _rapid_lock:
        if _rapid is not None:
            return _rapid or None
        try:
            from rapidocr_onnxruntime import RapidOCR
            _rapid = RapidOCR()
        except Exception:
            _rapid = False
    return _rapid or None


def ocr_by_rapid(path):
    """用 RapidOCR 识别，返回文本；引擎不可用返回 None；识别失败抛异常由调用方处理。"""
    eng = get_rapid()
    if not eng:
        return None
    result, _elapse = eng(path)
    lines = []
    for item in (result or []):
        try:
            box, txt = item[0], item[1]
            lines.append((min(p[1] for p in box), min(p[0] for p in box), str(txt)))
        except Exception:
            continue
    lines.sort(key=lambda t: (round(t[0] / 12), t[1]))   # 按行聚合（y 分桶）再按 x 排
    return "\n".join(t[2] for t in lines if t[2].strip())


def do_ocr(req):
    """支持两种输入：容器里可读的 path，或直接把图片 base64 传进来（不依赖路径映射）。
    引擎优先 RapidOCR（pip 装、无需 root），没有再用 tesseract。"""
    tmp = None
    b64 = req.get("b64")
    if b64:
        try:
            if b64.startswith("data:"):
                b64 = b64.split(",", 1)[1]
            tmp = tempfile.NamedTemporaryFile(prefix="ocr-", suffix=".png", delete=False)
            tmp.write(base64.b64decode(b64))
            tmp.close()
            path = tmp.name
        except Exception as exc:
            return {"ok": False, "error": "cannot decode inline image: %s" % exc}
    else:
        path = resolve(req.get("path", ""))
        if not path:
            return {"ok": False, "error": "file not found from container: %s (check ping.sdcard_view, or pass b64 instead)" % req.get("path")}
    lang = req.get("lang") or "chi_sim+eng"
    try:
        try:
            text = ocr_by_rapid(path)
            engine = "rapidocr"
        except Exception as exc:
            return {"ok": False, "error": "rapidocr failed: %s" % exc}
        if text is None:
            tess = shutil.which("tesseract")
            if not tess:
                return {"ok": False, "error": "no OCR engine. Install in the container WITHOUT root: pip3 install --user rapidocr-onnxruntime"}
            out = subprocess.run([tess, path, "stdout", "-l", lang],
                                 capture_output=True, text=True, timeout=120)
            if out.returncode != 0:
                return {"ok": False, "error": (out.stderr or "tesseract exited %d" % out.returncode)[:500]}
            engine = "tesseract"
            text = "\n".join(l for l in out.stdout.splitlines() if l.strip())
        truncated = False
        if len(text) > 8000:
            text = text[:8000]
            truncated = True
        return {"ok": True, "engine": engine, "lang": lang,
                "chars": len(text), "truncated": truncated, "text": text}
    finally:
        if tmp is not None:
            try:
                os.unlink(tmp.name)
            except OSError:
                pass


def do_crop(req):
    try:
        from PIL import Image
    except Exception:
        return {"ok": False, "error": "Pillow not installed in the container (pip install pillow)"}
    path = resolve(req.get("path", ""))
    if not path:
        return {"ok": False, "error": "input file not visible from container"}
    box = req.get("box") or []
    if len(box) != 4:
        return {"ok": False, "error": "box must be [x,y,w,h]"}
    out = req.get("out") or (path.rsplit(".", 1)[0] + "-crop.png")
    try:
        with Image.open(path) as im:
            x, y, w, h = [int(v) for v in box]
            im.crop((x, y, x + w, y + h)).save(out, "PNG")
        return {"ok": True, "out": out, "size": os.path.getsize(out)}
    except Exception as exc:
        return {"ok": False, "error": "crop failed: %s" % exc}


def do_diff(req):
    try:
        from PIL import Image, ImageChops
    except Exception:
        return {"ok": False, "error": "Pillow not installed in the container (pip install pillow)"}
    a, b = resolve(req.get("a", "")), resolve(req.get("b", ""))
    if not a or not b:
        return {"ok": False, "error": "one of the images is not visible from container"}
    try:
        with Image.open(a) as ia, Image.open(b) as ib:
            ia, ib = ia.convert("RGB"), ib.convert("RGB")
            if ia.size != ib.size:
                return {"ok": True, "same_size": False, "changed_ratio": 1.0}
            diff = ImageChops.difference(ia, ib).convert("L")
            hist = diff.histogram()
            changed = sum(hist[16:])           # 忽略轻微压缩噪声
            total = ia.size[0] * ia.size[1]
        return {"ok": True, "same_size": True,
                "changed_ratio": round(changed / float(total), 4),
                "changed": changed > total * 0.002}
    except Exception as exc:
        return {"ok": False, "error": "diff failed: %s" % exc}


def do_fileinfo(req):
    path = resolve(req.get("path", ""))
    if not path:
        return {"ok": False, "error": "file not visible from container"}
    st = os.stat(path)
    out = {"ok": True, "path": path, "size": st.st_size}
    try:
        from PIL import Image
        with Image.open(path) as im:
            out["image"] = {"w": im.size[0], "h": im.size[1], "mode": im.mode}
    except Exception:
        pass
    return out


def handle(req):
    cmd = (req.get("cmd") or "").strip()
    if cmd == "ping":
        return {"ok": True, "caps": caps(), "pid": os.getpid(), "ocr_warmup": _warmed}
    if cmd == "ocr":
        return do_ocr(req)
    if cmd == "crop":
        return do_crop(req)
    if cmd == "diff":
        return do_diff(req)
    if cmd == "fileinfo":
        return do_fileinfo(req)
    return {"ok": False, "error": "unknown cmd: %s (valid: ping, ocr, crop, diff, fileinfo)" % cmd}


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            line = self.rfile.readline(MAXLINE)
            if not line:
                return
            req = json.loads(line.decode("utf-8", "replace"))
        except Exception as exc:
            self.wfile.write((json.dumps({"ok": False, "error": "bad request: %s" % exc}) + "\n").encode())
            return
        try:
            resp = handle(req)
        except Exception as exc:
            resp = {"ok": False, "error": "%s: %s" % (type(exc).__name__, exc)}
        self.wfile.write((json.dumps(resp, ensure_ascii=False) + "\n").encode("utf-8"))


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def warmup():
    """启动时后台预热：加载 RapidOCR 模型并跑一次完整推理管线。
    消掉首次真实 OCR 的 20s+ 模型加载成本。"""
    global _warmed
    try:
        eng = get_rapid()
        if eng:
            from PIL import Image
            tmp = tempfile.NamedTemporaryFile(prefix="warmup-", suffix=".png", delete=False)
            Image.new("RGB", (64, 32), "white").save(tmp.name, "PNG")
            tmp.close()
            try:
                eng(tmp.name)
            finally:
                try: os.unlink(tmp.name)
                except OSError: pass
        _warmed = True
        print("ocr warmup done (rapidocr=%s)" % bool(eng))
    except Exception as exc:
        print("ocr warmup skipped: %s" % exc)
    sys.stdout.flush()


def main():
    try:
        srv = Server((HOST, PORT), Handler)
    except OSError as exc:
        print("bind %s:%d failed: %s" % (HOST, PORT, exc))
        return 2
    print("phoneai worker listening on %s:%d  python=%s" % (HOST, PORT, sys.version.split()[0]))
    sys.stdout.flush()
    threading.Thread(target=warmup, daemon=True).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
