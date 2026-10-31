# MCP 工具手册

21 个工具，全部以 `phone_` 开头。参数以 `tools/list` 返回的 JSON Schema 为准，本文只列常用项。

## 通用约定

- **坐标**：默认是 `phone_ui` / `phone_screenshot` 里的**图像像素**（1080×2404 那套），工具内部自动映射到物理屏幕，不要自己换算。
- **`display`**：`0` = 主屏；`>0` = 后台屏的系统 id（`phone_display status` 里的 `display`）。
  面板标签上的「第几块」是 `slot`，仅供人看。
- **`return_ui`**：动作类工具默认 `true`，会在同一个进程里接着读一屏并附在返回里（`next_ui`），省一次往返。
- 所有返回都是**紧凑文本/JSON**；出错时 `isError=true`，第一行就是原因。

## 观察

| 工具 | 参数 | 说明 |
|---|---|---|
| `phone_status` | — | 机型、尺寸、坐标单位、电量、锁屏状态、守护进程是否在线 |
| `phone_ui` | `format`=text\|json, `display` | 读界面。头部 `w/h/sw/sh/pkg/snap/ver/n/state/tree`，之后一行一节点 |
| `phone_screenshot` | `format`=jpeg\|png, `quality`=40..100, `display` | 主屏走 `screencap`，后台屏走 ImageReader |
| `phone_wait` | `text`/`resource_id`/`package`, `timeout_ms`, `interval_ms`, `gone`, `display` | 等某元素出现/消失，内部轮询 |
| `phone_scroll_to` | `text`/`resource_id`, `direction`, `max_swipes`, `settle_ms`, `display` | 滚动直到目标出现（最多 20 次） |

## 动作

| 工具 | 参数 | 说明 |
|---|---|---|
| `phone_tap` | `x`,`y`, `expect_ver`, `return_ui`, `display` | 坐标点击，带 ±3px 拟人抖动 |
| `phone_swipe` | `x`,`y`,`end_x`,`end_y`,`duration_ms`=50..3000, `display` | 滑动；返回 `next_ui` |
| `phone_key` | `key`=HOME\|BACK\|ENTER\|DEL\|APP_SWITCH\|DPAD_*, `display` | 导航键 |
| `phone_click` | `node_id`/`resource_id`/`target_text` + `package`, `expect_ver`, `display` | 精确点击；目标不唯一会拒绝 |
| `phone_input` | `text`, `mode`=replace\|append, `resource_id`/`target_text`/`package` | 输入文字（无障碍 SET_TEXT），会**读回校验**，不会自动回车 |
| `phone_launch` | `package`（首选）/ `component` / `uri`, `display` | 启动 App；成功后自动附上该 App 的知识条目 |
| `phone_dismiss` | `strategy`=auto\|back\|close, `max_rounds`=1..4, `dry_run`, `verify`, `display` | 关弹窗 |
| `phone_batch` | `steps`=1..30, `final_ui`, `display` | 一次执行多步；每步 `op`=launch\|tap\|swipe\|key\|click\|input\|wait\|wait_change\|wait_text\|screenshot |

## 后台屏

| 工具 | 参数 | 说明 |
|---|---|---|
| `phone_display` | `action`=create\|destroy\|status\|list\|hud, `width`,`height`,`dpi`, `name`, `slot`, `display` | 建/销屏（最多 4 块）。`destroy slot=2` 按「第几块」销，`destroy` 不带参数销全部；`hud on/off/toggle` 起停主屏悬浮球 |
| `phone_audio` | `action`=toggle\|mute\|unmute\|status | 后台屏静音。**默认开**：有屏时媒体音量压到 0，屏全销毁自动还原；面板喇叭按钮 / 网页 `/view` 的「静音」按钮是同一个开关 |

创建后返回：

```
background screen #2 ready (2 active; system display id 44; muted).
Pass display=44 to phone_launch / phone_ui / phone_tap / ...
```

## 核实与重放

| 工具 | 参数 | 说明 |
|---|---|---|
| `phone_assert` | `conditions`, `display` | 规则核实：`text=`（必须可见）/`absent=`/`package=`/`state=`/`quality=`，`\|` 分隔。返回 `pass` + 每条 `ok` + 屏幕原文 |
| `phone_replay` | `action`=run\|save\|list\|show\|clear, `route`=last\|<名字>, `name`, `display` | 重放录制好的动作序列；逐步核对「包名 + 锚点文字」，不符即停并报告 `diverged_at` |

## 可选（依赖手机上的 Linux 容器 / 特色硬件）

| 工具 | 参数 | 说明 |
|---|---|---|
| `phone_ocr` | `path`, `fresh`, `lang` | 截图后交给容器里的 tesseract；`fresh=true` 会先等画面静止 |
| `phone_ocr_system` | — | 走系统自带 OCR（PaddleOCR），比 tesseract 快 |
| `phone_py` | `cmd`=ping\|ocr\|crop\|diff\|fileinfo, `path`,`a`,`b`,`box`,`out`,`lang` | 容器 python 的原始通道 |
| `phone_wake` | — | 唤醒 + 解锁 + 回读界面 |
| `phone_backscreen` | `action`=status\|reset\|text\|preset, `text`（≤32 字）, `name` | StepX 背屏点阵文字 |

## 典型调用序列

```text
phone_display {action: create, name: "B站"}        → display 47 (第1块)
phone_launch  {package: "tv.danmaku.bili", display: 47}
phone_ui      {display: 47}                        → 一行一节点
phone_batch   {display: 47, steps: [
                 {op: "click", target_text: "热门"},
                 {op: "swipe",  x: 540, y: 1800, end_x: 540, end_y: 600}
               ]}                                   → 一次往返
phone_assert  {display: 47, conditions: "text=热门|package=tv.danmaku.bili"}
phone_display {action: destroy, slot: 1}
```

## 后台屏静音（phone_audio）

```text
phone_audio {action: status}   → {"mute":true,"muted":true,"volume":0,"max":60,"prev":2,"screens":1}
phone_audio {action: unmute}   → volume 还原成 prev（这里是 2）
phone_audio {action: toggle}   → 翻转
```

规则：

- 默认 `mute=true`；**只要有后台屏存在**就把媒体流压到 0，最后一块销毁时自动还原；
- 手动按音量键（或别的应用把音量调上来）会自动解除静音，不会跟你抢音量；
- 这是**媒体流级别**的静音。Android 没有按屏/按应用静音的公开接口（见 `docs/pitfalls.md`），
  所以静音期间主屏上放的音乐也会一起没声。
