# 手机 Linux 容器里的 python 怎么给 MCP 用

## 一、它在哪

| 项目 | 实测结果 |
|---|---|
| 容器根文件系统 | `/mnt/openclaw/rootfs`（`/dev/block/loop46` 挂载的 ext4 镜像） |
| 宿主进程 | `ubuntu_zygote`（root）、`com.stepos.stepclaw` |
| 权限 | `drwx------ root root`，**Android shell（uid 2000）进不去**；`adb root` 在正式版不可用，`run-as` 也无效 |
| 网络 | 与 Android **共用同一网络命名空间**（容器里的 OpenClaw 网关 `127.0.0.1:18789` 从 shell 能直接访问） |
| 存储 | `/mnt/openclaw/rootfs/storage/emulated` 是真实存储的 fuse 挂载；`storage/emulated/0` 被覆盖成 tmpfs（所以容器里 `/sdcard` 可能是“假”的，需要技能重新 bind 才能看到真文件） |

**为什么不能直接把 python 拷出来用**：容器里是 Ubuntu 的 glibc 版 python，Android 用户态是 bionic，
二进制依赖对不上，拷出来必然 `No such file or directory`。它只能在容器里跑。

## 二、桥怎么走

```
OpenCode(MCP, shell)  --TCP 127.0.0.1:19085-->  worker.py（容器内 python）
        ↑                                              ↓
   /sdcard/Documents/PhoneAI/py/  ←—— 共享文件（截图、裁剪结果）
```

已部署：

- 容器侧脚本：`/sdcard/Documents/PhoneAI/py/worker.py`（本地副本 `py/worker.py`）
- MCP 新工具：`phone_py`、`phone_ocr`
- `phone_status` 增加 `python_worker: up|down` 与 `python_port`

## 三、启动 worker（只需一次）

在手机的 Linux 里执行（可以让小跃用 android-filesystem 技能跑，或 ClawX 终端）：

```bash
nohup python3 /sdcard/Documents/PhoneAI/py/worker.py \
  > /sdcard/Documents/PhoneAI/py/worker.log 2>&1 &
```

如果提示找不到 `/sdcard` 下的文件，说明容器里 `/sdcard` 指向了 tmpfs，换成真实存储路径：

```bash
nohup python3 /storage/emulated/0/Documents/PhoneAI/py/worker.py \
  > /storage/emulated/0/Documents/PhoneAI/py/worker.log 2>&1 &
```

想开机自启就把它写进容器的 `/etc/rc.local` 或 systemd（容器有 root）。

验证：让 MCP 跑一次 `phone_status`，看 `python_worker` 是否变成 `up`；或直接 `phone_py {"cmd":"ping"}`。

## 四、桥能干什么

| 命令 | 作用 | 依赖 |
|---|---|---|
| `ping` | 报 python 版本、Pillow、tesseract 与语言包、容器里 `/sdcard` 是否可见 | 无 |
| `ocr` | 把截图转成文字（默认 `chi_sim+eng`） | tesseract + 中文语言包 |
| `crop` | 按 `[x,y,w,h]` 裁剪大图，只把关键区域给模型看 | Pillow |
| `diff` | 两张截图差异比例，判断“这一下点击到底有没有生效” | Pillow |
| `fileinfo` | 文件大小/图片尺寸 | 无 |

对应 MCP 工具：

- `phone_ocr {fresh:true}` —— 直接截当前屏 → OCR → 返回纯文本。**这是 WebView/游戏画面最缺的能力**：
  压测时夸克浏览器那页无障碍树只有 16 个节点，模型只能靠“看截图”读天气，OCR 能把它变成准确文字。
- `phone_py {cmd:"diff",a:"…",b:"…"}` —— 点击前后各截一张，判断界面有没有变化，避免盲目重复点击。
- `phone_py {cmd:"crop",path:"…",box:[x,y,w,h]}` —— 只截关键区域，省 token。

依赖缺了会明确报错，不会静默失败。

**OCR 引擎（2026-10-22 更新）**：容器非 root 装不了 apt 包，改用 **RapidOCR**
（`pip3 install --user rapidocr-onnxruntime`，免 root，中文效果优于 tesseract），
tesseract 降为后备引擎；OCR 返回带 `engine` 字段标明所用引擎。
容器内一键初始化（装依赖 + 重启 worker + 冒烟自检）：

```bash
bash /storage/emulated/0/Documents/PhoneAI/py/setup.sh
```

## 五、安全边界

- worker 只接受 `ping/ocr/crop/diff/fileinfo` 五个白名单命令，**不提供任意代码执行**——
  即使模型被屏幕上的文字诱导，也拿不到 shell。
- worker 监听 `127.0.0.1`，不接受外部连接（手机没有 root 的话外部也进不来）。
- 传过去的图片路径都在 `/sdcard/Documents/PhoneAI/py/in/` 下，OCR 结果只回文字，不回图片。
