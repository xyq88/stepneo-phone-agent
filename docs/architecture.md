# 架构

## 三层

| 层 | 位置 | 职责 |
|---|---|---|
| **控制层** | 电脑（Mac） | `mcp/phone-mcp.sh`：一个 stdio MCP server，21 个 `phone_*` 工具。所有操作都落到 `adb shell`，不依赖宿主系统 |
| **执行层** | 手机（uid 2000） | `device/sdcard-watcher.sh`：轮询任务文件 → 调 `opencode run` 跑本地模型 → 模型通过 MCP 工具操作界面 → 写结果 |
| **能力层** | 手机（uid 2000） | `daemon/PhoneUiDaemon`（app_process 常驻）：无障碍读树/点击/输入、虚拟屏与取帧、HTTP 实况、断言、重放 |

三层之间只有两条通道：

```
MCP server ──(adb shell，每次调用一个进程)──▶ 手机
MCP server ──(nc 127.0.0.1 19080)──────────▶ PhoneUiDaemon（长连接，只发一行命令，回一行 JSON）
```

守护进程是性能关键：一次 `ui` 调用 0.3–0.6s，而 `uiautomator dump` 每次要 1–3s。

## 任务协议

```
/sdcard/Documents/PhoneAI/
├── cmd.txt        任务正文（投递时必须让 mtime 变新）
├── status.txt     idle | running <id> | completed <id> | failed <id>
├── result.txt     模型最终回答
├── error/         每次运行的 stderr（也是工具调用流水）
├── knowledge/     <包名>.md —— App 知识，launch 后自动附在返回里
├── routes/        last.jsonl（自动录制）与命名路线（重放用）
├── pace.txt       需要拟人节奏的包名前缀（默认不存在）
└── py/            python worker
```

任务正文用「路由」区分处理方式（A=纯文本，B=文件/数据，C=App 界面操作），watcher 只对 C 注入界面操作提示词。

## 单任务生命周期

1. 投递 `cmd.txt`（mtime 变新）→ watcher 的 1s 轮询发现变化，算 body 的 md5 去重
2. 写 `status.txt = running <id>`，清空 `routes/last.jsonl`
3. `opencode run` 带提示词启动（本地模型，走 19092 隧道连 provider）
4. 模型调 `phone_*` 工具 → MCP → `adb shell sh phone-mcp.sh` → `nc` 到守护进程 → 结果回到模型
5. 结束：写 `result.txt`、`status.txt = completed/failed`
6. 超时可配（`config/task-timeout`，默认 900s）

## 守护进程内部

```
PhoneUiDaemon (app_process, 单进程)
├── 主线程       接受 19080 上的 nc 连接，一行命令 → 一行 JSON
├── Accessibility 读树（getWindowsOnAllDisplays 按 displayId 过滤）
├── 后台屏池     LinkedHashMap<displayId, Bg>，最多 4 块，每块 slot=第几块
│   └── 取帧线程   acquireLatestImage → copyPixelsFromBuffer → 缩略预览（双缓冲）
├── HTTP 19086   /status /result /task  /view /frame.jpg /input
└── 快照状态     上一屏（增量、稳定编号、效果判定都基于它）
```

### 交互协议（和模型之间的契约）

| 机制 | 做法 | 解决什么 |
|---|---|---|
| 紧凑树 | 一行一节点：`@e12 TextView "搜索" id=search @38,874 169x253 click` | 全量 JSON 7.5KB→1.3KB，模型每步少读 6KB |
| 稳定编号 | `@eN` 跨快照沿用：键唯一 + 同 App + 位移 ≤ 短边 12% | 「上一屏的 id 这屏还能点」，不再逼模型用坐标 |
| 增量树 | `ui since=sN` 只回变化节点 + `diff{added,removed,moved,focusMoved}` | 小变化时省 token |
| 效果判定 | 动作后返回 `done/small_change/no_effect/place_changed` | 模型不用猜「到底点上了没」 |
| 树质量 | `tree=adequate/partial/unusable`（有文字元素比例） | 决定要不要截图/OCR |
| 屏幕状态 | `state=normal/blank/loading/protected/needs_human` | 支付/验证码/防截屏自动停 |
| 卡住记账 | 同一动作重复 N 次、连续无变化 → `stuck.advice` | 治「原地空转烧步数」 |
| 上限识别 | 动作后扫描**新出现**的短文字，26 条中英词表 | 「今日次数已用完」直接报告 |
| 路径重放 | 每个动作自动记 `op/pkg/anchor`，重放逐条核对 | 固定路径不调模型，秒级完成 |
| 批处理 | `phone_batch` 1..30 步，末尾统一回传界面 | 减少往返 |

## 虚拟屏（后台屏）

```java
// flags = PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL
//        |TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|TOUCH_FEEDBACK_DISABLED|OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED
VirtualDisplay vd = displayManager.createVirtualDisplay(name, w, h, dpi, reader.getSurface(), flags);
```

- 画面只能从 `ImageReader` 取（`screencap -d N` 对虚拟屏无效），所以每块屏有一条取帧线程；
- 取帧线程把整帧缩到 640 宽存进**双缓冲预览**，HTTP 取帧只做一次 JPEG 编码；
- 没人看的时候不拷贝（只 `close()` 排空 buffer，否则会把生产端卡死），但每秒留一张底片；
- `displayId` 由系统自增分配、不回收，所以对外只显示 `slot`（1..4，取最小空位）。

## 主屏悬浮球

`com.phoneai.hud`（12KB，纯平台 API）：

```
HudService（前台服务）
├── 悬浮球      54dp 圆标，显示后台屏数量，可拖动，不抢焦点
├── 面板        点开 → 顶部标签（第几块）+ 实时画面（~20fps）+ 底栏
└── 触摸转发    轻点→/input?kind=tap，拖动→/input?kind=swipe → input -d N
```

daemon 在「第一块屏创建」时 `am start-foreground-service`、最后一块销毁时 `am stopservice`；
`config/hud` 可设 `off|on|auto`。

## 为什么把能力放在 app_process 而不是 App

App 需要安装、需要权限弹窗，改一行 Java 就要重装；`app_process` 用 shell 身份直接跑，
`adb push` 一个 dex 就能升级。代价是**没有窗口能力**（见 [pitfalls](pitfalls.md)），所以只有悬浮球是 App，其余全在 daemon。
