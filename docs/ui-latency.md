# UI 操作延迟优化（2026-10-22）

## 结论先说

原来的瓶颈确实是「每次 UI 操作都新起一个 JVM」，但它**不是**整体慢的主因。改完之后：

| 操作 | 改前 | 改后（同会话内） |
|---|---|---|
| phone_ui（读界面树） | ~332 ms | 21–36 ms |
| phone_tap（点击坐标） | ~795 ms | 22–37 ms |
| phone_click / phone_input | ~340 ms | 22–32 ms |
| 连续 6 次点击 + 回读界面 | 6 次调用 ≈ 2 s，且要 6 次模型往返（≈42 s） | 1 次 phone_batch，319–540 ms |

但一次真实任务的实测（计算 12×34，总时长 74 s）：

- 设备侧全部工具耗时合计 ≈ **2.75 s（3.7%）**
- 模型「想下一步」的间隔中位数 ≈ **7 s**，占 96%

也就是说：UI 已经压到几十毫秒级，剩下的时间几乎全是免费模型在思考。想再快只能减少「模型往返次数」（批量工具）或换更快的模型。

## 改了什么

### 1. 常驻 UI 守护进程（`phone-ui-daemon.jar`）

原 `phone-ui-helper.jar` 每次调用都是 `app_process` 起一个新 JVM，并重新注册一次
UiAutomation（无障碍测试服务）。现在改成常驻进程：一次连接、长期复用，通过
`127.0.0.1:19080` 收单行文本命令，返回两行（`0/1` 状态码 + JSON）。

支持的请求（输出 JSON 与旧版**完全一致**，上层无需改动）：

```
ping | geometry | ui | click <json文件> | input <json文件> | resize <输入png> <输出png> | quit
```

源码与构建：`daemon/PhoneUiDaemon.java`、`daemon/build.sh`（需要 JDK + r8/d8 + android stub jar，
脚本头部写了国内镜像的下载命令）。手机上安装为 `/data/local/tmp/stepneo-codex/phone-ui-daemon.jar`。

### 2. `phone-mcp.sh` v3

- 所有 UI 操作走守护进程，不再起 JVM；
- 屏幕几何信息（`geometry`）会话开始时读一次并缓存，**取消**了每次 tap/swipe 前的重复调用；
- **删掉**每个动作后固定的 `sleep 0.4`；
- 审计日志多了 `ms` 字段，可以随时看每个工具的真实耗时；
- 新增工具 **`phone_batch`**：一次请求跑 2–30 个动作（launch/tap/swipe/key/click/input/wait），
  失败即停，最后回读一次界面。这是真正省时间的地方——省的是模型往返，不是毫秒。

### 3. `sdcard-watcher.sh`

- 委托提示词改成「下一步 2–5 个动作确定时，用一个 phone_batch 调用」；
- 轮询间隔 2 s → 1 s；
- 启动时预热守护进程（重启手机后第一个任务不必再等冷启动）。

## 兜底与回滚

| 场景 | 做法 |
|---|---|
| 想临时回到旧的一次性模式 | `touch /data/local/tmp/stepneo-codex/config/oneshot`（下次 MCP 会话生效） |
| 守护进程起不来 | 脚本自动退回一次性模式，不会整条链路失败 |
| 完全回滚 | `cp phone-mcp.sh.bak phone-mcp.sh`（手机上保留了旧版备份） |
| 手动停守护进程 | `printf 'quit\n' \| nc 127.0.0.1 19080` |

## 注意

- 守护进程会**长期占用**系统的 UiTestAutomation（一次只能注册一个）。如果哪天发现小跃自带的
  屏幕代理、或别的自动化工具失效，用 `config/oneshot` 切回一次性模式即可。
- 手机重启后守护进程不会自动起来：`sdcard-watcher.sh` 启动时会拉起，或第一次调用 MCP 时自动拉起。
- 坐标仍是「图片像素」体系，tap/swipe 会自动映射到物理屏幕，接口没变。
