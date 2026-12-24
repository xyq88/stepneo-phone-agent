# stepneo-phone-agent

把一台 Android 手机变成 **AI 的本地执行终端**：模型通过 MCP 工具直接读写界面、点按滑动、跑 App 流程；
任务在**虚拟屏（后台屏）**上执行，主屏照常使用；想看的时候点主屏上的悬浮球就能看到后台画面、还能直接操作。

> 全部基于 **adb shell 身份（uid 2000）**，不需要 root、不需要 Shizuku、不需要安装 Xposed。
> 原生适配：StepX Neo（PZ261A / StepOS，Android 16），其他 Android 11+ 机型理论上通用。

| 悬浮球（收起，球上数字 = 后台屏数量） | 面板展开（实时画面 + 直接操作后台屏） | 默认静音（喇叭变红，底栏带「静音」） |
|---|---|---|
| ![悬浮球](docs/images/bubble.jpg) | ![面板](docs/images/panel.jpg) | ![静音](docs/images/panel-muted.jpg) |

人工拉宽到 97% 屏宽时（画面按宽度铺满，底部会裁掉一点）：

![缩放](docs/images/panel-resized.jpg)

```
         ┌─────────────── 电脑/Mac ───────────────┐        ┌──────────── 手机 ────────────┐
 任务文本 │  scripts/deploy.sh   daemon/build.sh   │  adb   │  sdcard-watcher.sh (shell)   │
 ────────▶│  mcp/phone-mcp.sh  ◀──────────────────┼───────▶│    ├─ 读 cmd.txt              │
         │   （22 个 phone_* 工具）               │  stdio │    ├─ opencode run（本地模型）│
         │  bridge/phone-remote-mcp.py（反向）     │        │    ├─ 调 phone_* 工具         │
         └───────────────────────────────────────┘        │    └─ 写 result.txt           │
                                                          │  PhoneUiDaemon (app_process) │
                                                          │    ├─ 无障碍读树/点击/输入     │
                                                          │    ├─ 虚拟屏 1..4 + 取帧线程   │
                                                          │    └─ HTTP :19086 实况/注入   │
                                                          │  com.phoneai.hud（悬浮球 App）│
                                                          └──────────────────────────────┘
```

## 它能干什么

- **后台执行**：任务跑在一块隐藏的虚拟屏上，你的主屏（微信、短视频、游戏）不受影响，最多可同时开 4 块。
- **看得见、点得着**：主屏悬浮球显示当前有几块屏，点开就是实时画面（约 20fps），可以直接在面板上点按/滑动操作那块屏。
- **可拖可缩放**：面板按住顶栏/底栏两侧就能拖着走（位置记住）；**底栏中间那条横把柄上下拉**改大小——
  上拉缩小、下拉放大，底边跟着手指走，顶栏不动。
  首次打开是**半屏宽**（540px，画面完整不裁切）；你调过的**尺寸和位置会记住**，重启悬浮球后照旧还原（存在 SharedPreferences，清 App 数据可复位）。
- **默认静音**：只要有后台屏在跑，媒体音量就被压到 0（面板右上角喇叭图标一键开关，底栏显示「静音」）；屏全销毁后自动还原成原来的音量。手动按音量键可随时解除。
- **不靠坐标猜**：把无障碍树压成「一行一节点」的紧凑文本，动作后立刻回传结构化效果（`done / small_change / no_effect / place_changed`）。
- **跨轮稳定的元素编号**：`@e12` 在同 App、位置没大变的条件下跨快照沿用，不用每步重新认。
- **固定路径零模型重放**：录一遍动作，之后 `phone_replay` 直接跑，逐步核对包名 + 锚点文字，对不上就停。
- **结果核实**：`phone_assert text=15|package=...` 用规则核对屏幕，终结「模型自称完成」。
- **省 token 的批量**：`phone_batch` 把连续动作合并成一次调用；滑动/点击默认带回新界面（`next_ui`）。
- **任务结束自动清场**：任务无论正常结束、失败还是被中止，执行器都会销毁全部后台屏并关掉悬浮球（新任务开始前也会先清一次），不依赖模型自己调 `phone_display destroy`。

## 目录

```
├── mcp/phone-mcp.sh            # MCP server（stdio，22 个工具），跑在电脑侧，通过 adb 驱动手机
├── device/sdcard-watcher.sh    # 手机侧执行器：轮询 cmd.txt → 跑 opencode → 写 result.txt
├── device/py/                  # 手机 Linux 容器里的 python 桥（OCR/裁剪/差分）
├── device/opencode.json        # opencode 配置样例（把 phone-mcp.sh 注册成 MCP）
├── daemon/                     # 常驻 UI 守护进程（Java + app_process）
│   ├── PhoneUiDaemon.java      #   无障碍读取/点击/输入、虚拟屏、取帧、HTTP、断言、重放
│   ├── probes/                 #   写代码前用来摸系统能力的探针
│   └── web/view.html           #   浏览器实时查看后台屏
├── app/                        # 主屏悬浮球 APK（12KB，无第三方依赖，手搓构建）
├── bridge/phone-remote-mcp.py  # 反向 MCP：外部 AI 通过它把任务丢给手机
├── scripts/                    # deploy / doctor / 拉起 / 换 key / 下载工具链
├── docs/                       # 架构、性能、踩坑、工具手册、历史评测
└── extras/                     # StepX 专属（壁纸、背屏），可选
```

## 快速开始

前置：`adb` 可用、手机已开 USB 调试（或无线调试配对）、手机上有 `nc`/`sh`（Android 自带）。

```bash
git clone https://github.com/xyq88/stepneo-phone-agent.git
cd stepneo-phone-agent

./scripts/fetch-toolchain.sh        # 下 JDK / r8 / android-all 到 .toolchain（约 60MB）
./daemon/build.sh                   # 产出 daemon/phone-ui-daemon.jar
./scripts/deploy.sh                 # 推送 + 重启 + 校验 + 体检

# 投一个任务（任务协议见 device/sdcard-watcher.sh 顶部注释）
./scripts/deploy.sh --check         # 随时只体检，不改任何东西
```

跑第一个任务：

```bash
cat > /tmp/task.txt <<'EOF'
路由：C（App 内界面操作），NONE
目标：打开计算器算 7+8
起点：手机桌面
步骤：
1. 用包名 com.stepos.calculator 启动计算器
2. 依次点 7 + 8 =，读出结果
成功判据：答案里出现 15
EOF
# 投递（注意必须用 base64 写入，adb push 会保留旧 mtime 导致不触发）
B64=$(base64 -i /tmp/task.txt | tr -d '\n')
adb shell "echo '$B64' | base64 -d > /sdcard/Documents/PhoneAI/cmd.txt"
adb shell "cat /sdcard/Documents/PhoneAI/status.txt"   # running → completed
adb shell "cat /sdcard/Documents/PhoneAI/result.txt"
```

想装主屏悬浮球（可选，但强烈推荐）：

```bash
./scripts/fetch-toolchain.sh --apk  # 额外下 aapt2 + platform android.jar
./app/build-apk.sh                  # 产出 app/build/phoneai-hud.apk
adb install -r app/build/phoneai-hud.apk
adb shell cmd appops set com.phoneai.hud SYSTEM_ALERT_WINDOW allow
```

之后只要有后台屏，主屏上就会出现悬浮球；任务结束自动消失。

## 工具一览（22 个）

| 工具 | 作用 |
|---|---|
| `phone_status` | 机型/尺寸/电量/锁屏状态/守护进程是否在线 |
| `phone_ui` | 读当前界面（一行一节点，含 `snap/ver/state/tree`） |
| `phone_screenshot` | 截图（主屏走 screencap，后台屏走 ImageReader） |
| `phone_tap` / `phone_swipe` / `phone_key` | 坐标点按、滑动、导航键；默认带回新界面 |
| `phone_click` | 按 `node_id` / `resource_id` / `target_text` 精确点击 |
| `phone_input` | 输入文字（无障碍 SET_TEXT，会读回校验） |
| `phone_launch` | 按包名/组件/深链启动 App |
| `phone_wait` / `phone_scroll_to` | 等某文字出现/消失；滚动直到找到目标 |
| `phone_batch` | 一次调用执行 1..30 个动作，末尾统一回传界面 |
| `phone_dismiss` | 关弹窗/返回（多种策略，可预演） |
| `phone_display` | 建/销后台屏（最多 4 块，按「第几块」编号）、开关悬浮球 |
| `phone_audio` | 后台屏静音开关（toggle/mute/unmute/status），默认开 |
| `phone_assert` | 规则核实屏幕内容（text/package/state/quality） |
| `phone_replay` | 录制→零模型重放固定路径（run/save/list/show/clear） |
| `phone_ocr` / `phone_ocr_system` / `phone_py` | OCR 与 python 桥（可选，需容器） |
| `phone_wake` / `phone_backscreen` | 唤醒解锁；StepX 背屏文字 |

详见 [`docs/mcp-tools.md`](docs/mcp-tools.md)。

## 设计要点

- **为什么用虚拟屏**：主屏只有一块，任务和用户抢屏就会互相干扰。`VirtualDisplay` + 独立焦点让任务有自己的屏，
  `am start --display N` 把 App 起在上面，`input -d N` 注入，读树用 `getWindowsOnAllDisplays()` 按 displayId 过滤。
- **为什么悬浮球是个 App**：`app_process`（shell）在这台 ROM 上 **开不了任何窗口**——`WindowManagerService`
  在 `openSession` 就要求调用方是 AMS 登记进程（`Unknown pid`）。所以悬浮球由一个 12KB 的 App 画，daemon 只负责起停。
- **为什么不是 60fps**：链路是 `VirtualDisplay → ImageReader(RGBA) → 缩放 → JPEG → HTTP → 解码 → 绘制`，
  单帧编解码约 30ms，20fps 是这台机的折中上限。数字见 [`docs/performance.md`](docs/performance.md)。
- **踩过的坑**：[`docs/pitfalls.md`](docs/pitfalls.md) —— 从 `adb push` 的 mtime、`case` 分支漏 `return`，
  到 ROM 的窗口会话限制，都记在里面。

## 手机重启后怎么恢复

手机重启只会丢一件事：`app_process` 跑的 **daemon**（不是系统服务，开机没人拉起它）。
悬浮球 APK、`/data/local/tmp` 里的文件、已装的 App 都不会丢。所以恢复 = 重新拉起 daemon：

```bash
./scripts/attach.sh          # 找设备 -> 按需部署 -> 拉起 daemon -> 拉起悬浮球 -> 体检
./scripts/attach.sh --wait 120   # 开机时设备还没就绪：最多等 120 秒
./scripts/attach.sh --no-hud     # 只拉起 daemon，不启动悬浮球
./scripts/attach.sh --quiet      # 静默模式（launchd 定时任务用，没消息就一声不吭）
PHONE_SERIAL=xxx ./scripts/attach.sh   # 设备不止一台时，指定序列号
```

- **插着 USB**：手机重启后跑一次就行（也可挂个 launchd 定时任务，见下）
- **不想插线**：开发者选项打开「**无线调试**」并与本机 `adb pair` 一次；之后 `attach.sh`
  会用 `adb mdns services` 自动发现端口并连上（手机和电脑需在同一 Wi-Fi）

自动跑（macOS）：

```bash
# 1) 装 agent（注意路径：在任意目录下都用绝对路径）
#    先编辑 scripts/com.phoneai.attach.plist 里的脚本路径，改成你本机 clone 的绝对路径
cp scripts/com.phoneai.attach.plist ~/Library/LaunchAgents/
# 2) 注册并在你自己的终端里执行（这一步在受限环境/沙箱里会报 EIO，正常终端可以）
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.phoneai.attach.plist
# 3) 立即跑一次验证（应看到 daemon 被拉起）
launchctl kickstart -k gui/$(id -u)/com.phoneai.attach
launchctl print gui/$(id -u)/com.phoneai.attach | grep -E "state|runs|last exit"
# 之后登录即跑一次、每 2 分钟检查一次，掉线自动重连；日志 /tmp/phoneai-attach.log
```

### 为什么不能做成一个纯 App

这套能跑起来，靠的是 **shell 身份（uid 2000）**，普通 APK 拿不到这些能力：

| 能力 | 普通 App | 说明 |
|---|---|---|
| 建虚拟屏 / 截虚拟屏 | ✅ | `DisplayManager` + `ImageReader` 是公开 API |
| 把别的 App 启动到虚拟屏 | ❌ | `setLaunchDisplayId` 需要系统/特权权限 |
| 把点击注入到虚拟屏上的 App | ❌ | 无障碍 `dispatchGesture` 只作用于主屏；跨屏要 `INJECT_EVENTS` |
| 读虚拟屏上别的 App 的界面树 | ❌ | `getWindows()` 只给主屏窗口 |
| 主屏上读树/点击/截图/启动 | ✅ | 无障碍服务都能做 |

所以「后台屏跑别的 App」这部分**必然是 adb shell 身份**；能做成 App 的只有主屏自动化（另做一套，
体验会和后台屏割裂）。`attach.sh` 的做法不是绕过这个限制，而是把"重启后要手动敲的那几步"自动化。

## 已知限制

- 一次只能有一个悬浮球；面板一次看一块屏（点标签切）。
- 宽度优先的代价：拉宽到 97% 时，面板高度（受状态栏+导航栏限制，最高 2164px）装不下整幅 2404px 的画面，**底部约 13% 会被裁掉**（看不见也点不到）。想要完整画面，宽度保持在 83%（894px）以内即可——半屏默认就是完整的。
- 面板里不能打字（后台屏不弹输入法），文字输入走 `phone_input`。
- 面板上点按/滑动有 150–250ms 的 `input` 进程开销，不是手感级。
- 后台屏同样受 `FLAG_SECURE` 限制（画面全黑，状态会给 `protected`）。
- `phone_ocr` / `phone_py` 依赖手机上的 Linux 容器（StepX 特有），其他机型会返回 `not reachable`。
- 静音是**媒体流级别**的：Android 没有按屏/按应用静音的公开接口，所以后台屏静音期间，主屏上放的音乐也会被一起静音（面板里点一下喇叭即可恢复）。

## 许可

MIT。仅供个人自动化与研究使用；请遵守目标 App 的服务条款，不要用于刷量、抢购等违规场景。
