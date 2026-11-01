# 踩过的坑

按「症状 → 原因 → 解法」记，都是真机上撞出来的。

## 1. `app_process` 开不了任何窗口

**症状**：用 shell 身份加悬浮窗，`wm.addView` 抛
`IllegalStateException: Unknown pid=NNNN uid=2000`，`TYPE_APPLICATION_OVERLAY` / `TYPE_TOAST` 全不行。

**原因**：调用栈顶在 `com.android.server.wm.Session.<init>`（ROM 定制过），
要求在 `openSession` 时调用方是 AMS 登记过的进程；`app_process` 不是。

**解法**：窗口只能由**真实 App 进程**开。所以悬浮球做成 12KB 的 APK（`app/`），
daemon 只负责 `am start-foreground-service` / `am stopservice`。

## 2. 通知也发不出去

**症状**：`NotificationManager.notify` 报
`SecurityException: Caller android:2000 cannot post for pkg com.android.shell`。

**原因**：`createPackageContext("com.android.shell")` 拿到的 Context，`getOpPackageName()` 仍是 `android`。

**补充**：`cmd notification post` 能发，但**点击意图**被拒（`getIntentSender ... not allowed to send as package android`），
而且 `cmd notification` 没有 cancel 子命令——所以通知做不出「可点、可撤」的指示器。
发出去的测试通知只能用 `input swipe` 在通知栏里划掉。

## 3. `adb push` 不会触发任务

**症状**：`adb push task.txt cmd.txt` 之后 watcher 毫无反应。

**原因**：`adb push` 会保留本地文件的 mtime，watcher 只认「mtime 变新」。

**解法**：用 base64 通道写：

```bash
B64=$(base64 -i task.txt | tr -d '\n')
adb shell "echo '$B64' | base64 -d > /sdcard/Documents/PhoneAI/cmd.txt"
```

## 4. 重启后执行器全没了

**原因**：watcher / UI daemon 是 `app_process`（uid 2000），没有 root，注册不了 `BOOT_COMPLETED`，
ROM 也不会开机执行 `/data/local/tmp` 下脚本。

**解法**：`scripts/phoneai-up.sh` 一键拉起（幂等）+ `doctor.sh` 体检。
⚠️ **别删 `tmp/watcher.pid` 再拉起**——会绕过单实例守护起出两个执行器。

## 5. 虚拟屏的树里全是空容器

**症状**：B 站页面 300 个节点里绝大多数是「无文字 + 铺满整屏」的 `View`，模型被淹没只好改用截图。

**解法**：daemon 侧过滤「空文字 + 无 resource_id + 非 scrollable + 面积 > 50% 屏」；
`ui_compact` 也不输出宽度 ≥ 85% 屏的无文字 clickable 容器。300 → 78 节点（有文字 42）。

## 6. 树质量判据太激进

**症状**：某次任务 600s 超时，49 次调用里 20 次截图。

**原因**：B 站周榜是 WebView，文字占比天然低，被判 `partial` 后提示「take a screenshot」，
模型把整条任务切成 swipe+截图循环。

**解法**：判据放宽成「有 4 个以上带文字元素就算 adequate，只有空树才 unusable」；
`partial` 的提示改成「id 仍有效，缺一段文字就 OCR 一次，别整条切截图」。

## 7. 切屏点了没反应（要多点几次）

**症状**：悬浮球面板上点标签，明明点了却停在原来那块屏。

**原因**：`setData()` 里 `if (sel > 0) selDisplay = sel;` 每帧回包都覆盖用户选择，
50ms 内一张**旧屏的在途帧**回来就把刚切的标签顶回去了。

**解法**：选中态只在未初始化时跟随服务端；丢弃 `sel != selDisplay` 的迟到帧。

## 8. 面板刚打开是「等待画面…」

**原因**：为了省电，没人看的时候不拷贝帧；但**静态页面不会再产生新帧**，
把已产生的帧丢掉之后就永远没有画面了。

**解法**：空闲时每秒仍留一张底片；首次请求最多等 400ms 让取帧线程抓一帧。

## 9. 脚本里 `case` 分支漏了 `return`

**症状**：`phone_replay` / `phone_display` 调用后返回 `Unknown tool`，明明执行成功了。

**原因**：`phone-mcp.sh` 里有两个 `case "$name" in`（第一个做校验、第二个执行）。
加在**第一个** case 的分支如果只 `reply_text` 不 `return`，会继续落到第二个 case 的 `*`，
用 "Unknown tool" 覆盖掉刚写好的结果。

**解法**：凡是在第一个 case 里完整处理并回复的分支，末尾必须 `return`。

## 10. 抓树太快，拿到的是上一屏

**症状**：HOME 之后 `next_ui` 里还是旧 App。

**解法**：动作后先 `waitchange <ver>` 再抓；等不到也照抓，让 `ver` 自己说明。

## 11. `FLAG_SECURE` 页面永远全黑

**症状**：某些页面（支付、部分视频）截图全黑。

**解法**：取帧时 24×24 采样判全黑（99.5% 点每通道 ≤8）→ `state=protected`，
提示模型别猜，改为读节点树或停下来报告。

## 12. 后台屏上聚焦输入框，键盘弹到主屏

**原因**：虚拟屏没有设 `setDisplayImePolicy(displayId, LOCAL)`，输入法跟着主屏的焦点走。

**现状**：已知限制。文字输入走 `phone_input`（无障碍 SET_TEXT，不弹键盘）即可绕过；
面板上暂时不支持打字。

## 13. 想「只让后台屏没声」——五条路都是死路

需求很自然：后台屏跑视频别出声，主屏的歌照放。实测把五条看起来最像的路都试了一遍，
结论是 **Android 16 上 shell 身份做不到按屏 / 按应用静音**，只能压整个媒体流。

| 尝试 | 结果 |
|---|---|
| `VirtualDisplay` 创建时带音频参数 | `DisplayManager.createVirtualDisplay` 没有音频参数；虚拟屏的 App 走默认输出设备，和主屏混在一起 |
| `cmd appops set <pkg> PLAY_AUDIO ignore` | op 存在、能设置、`dumpsys appops` 也能看到，但 **AudioService 不执行**：设完 `dumpsys audio` 里播放器的 `mutedState` 仍是 `none`，声音照出 |
| `MediaController.setVolumeTo(0)`（按媒体会话静音） | 只对 `PLAYBACK_TYPE_REMOTE`（投屏）有效；本地播放的 `PlaybackInfo` 明确不支持调音量，调用无效 |
| `cmd audio ...` | 没有这个 shell 命令实现，`cmd audio -h` 输出为空 |
| AudioFlinger 的 `MULTI_APP_VOLUME` | 这台 ROM 的 AudioFlinger 编了 per-app volume（`mAppVolumeEnabled: true`），但没有对外接口，shell 摸不到 |

**所以最终做法**：`AudioManager.setStreamVolume(STREAM_MUSIC, 0)` —— 全局媒体流。

工程上补了三件事让它不烦人：

1. **只跟后台屏联动**：有屏才压 0，最后一块销毁时还原成压之前的音量（`prev`）；
2. **不抢用户的音量**：静音期间如果检测到音量被调上来（音量键 / 别的应用），
   1.5 秒后仍不为 0 就自动解除静音，保留用户设的值，不还原成旧值；
3. 面板喇叭按钮 / 网页按钮 / `phone_audio` 三个入口共用同一套状态，不会各说各话。

**代价**：静音期间主屏上播放的音乐也会一起静音。这是 API 限制，不是实现偷懒。

## 14. 悬浮面板拖动/缩放：三个坐标系坑

给面板加「拖动 + 缩放」时踩了一串坑，都是窗口坐标系的锅：

| 坑 | 现象 | 原因与解法 |
|---|---|---|
| 用 `getX()` 算位移 | 拖 300px 只走 113px | 窗口跟着手指走，view 内坐标随之漂移。改用 `getRawX()` |
| 逐帧累加 `getRawX()` | 拖 700px 走了 1061px | 窗口移动后系统重算事件坐标，增量会被二次计算。改成「按下点 + 总位移」 |
| 阈值前的位移被丢掉 | 总是少 24px（8dp 死区） | 只有 `moving` 之后才推进锚点，阈值那段一并算进去 |
| 用 `getDisplayMetrics().heightPixels` 夹紧 | 面板 y 卡在 290 再也下不去 | 那是**可用区**（2184），不是屏幕（2404）。改用 `getMaximumWindowMetrics()` |
| 用 `getHeight()` 夹紧 | 同上 | `getHeight()` 是视图高度，和窗口高度可能不同，用 `lp.width/height` |
| 缩放时边拖边改窗口尺寸 | 拖到一半就被系统 CANCEL | 窗口从手指下面缩走了，手指落到窗口外。解法：缩放时**钉住上边**，并让窗口高度至少包住「手指 y + 12dp」，松手再收回去（纵向拖动时手指一直在底边附近，仅需要很小的余量） |
| 从屏幕最底部起手 | 完全没反应 | 那一片是系统手势区（导航条），触摸根本到不了 overlay。把柄必须画在底栏里、离屏幕底边有一段距离 |
| 面板高度塞满屏幕 | 顶栏被状态栏盖住（状态栏 132px） | 居中/夹紧都要扣掉 `status_bar_height` + `navigation_bar_height`，否则顶栏的标签和按钮全被遮住 |

## 15. 「宽和高」在固定比例画面下是绑死的

后台屏是 1080×2404（比例 2.226）。面板宽度 w 一确定，画面高度就是 `w × 2.226`，再加 chrome（顶栏 36dp + 底栏 26dp = 190px）。

可用纵向空间只有 `2404 - 状态栏132 - 导航栏108 = 2164`，扣掉 chrome 只剩 1990px 给画面 → **不裁切时最大宽度 = 1990 / 2.226 ≈ 894px（83%）**。

所以「再宽 20%」和「完整显示整幅画面」不可能同时满足，只能三选一：

1. 宽度优先、裁掉画面底部（现在的做法：默认 97% 宽，裁 ~13%）；
2. 完整显示、宽度封顶 83%；
3. 面板高过屏幕（底栏和缩放把柄会被裁到屏外，必须先把手柄移到顶栏才安全）。

代码里对应 `applySize()`：`bodyH = min(w × aspect, availH - chrome)`，绘制时 `src` 按比例裁、`dst` 用可见高度，点击映射仍按顶部对齐计算的 `sc = W / sz[0]`，所以坐标不会错位。

## 16. `display` 参数上限写死 64，屏 id 涨过去后整个任务瞎掉

**症状**：任务日志里出现「The background display tool hit an ID-range limit, so I'll continue on the main screen」，
模型开始在**主屏**上操作；悬浮球面板一直「等待画面…」（后台屏上确实没有 App 在跑）。

**根因**：`displayId` 由 `DisplayManager` 全局自增、不回收（跑一天就过 64）。而 `mcp/phone-mcp.sh` 里
15 处校验写的是 `integer_between(0;64)`、6 处 schema 写的是 `maximum:64`。屏 id 一旦变成 65/66，
`phone_launch display=65` / `phone_ui display=65` 全部被参数校验拒掉，模型只能退回主屏。

**修法**：上限改到 `4095`（`integer_between(0;4095)` / `maximum:4095`）。

**教训**：任何「系统自增且不回收」的 id 都别写死上界；参数校验失败要能被模型看见（这次是 `isError` 但模型理解成"工具坏了"）。

## 17. 任务结束/被停止后，后台屏和悬浮球留在屏幕上

**症状**：在主屏上点了「停止生成」，任务确实停了，但后台屏还占着、悬浮球一直挂在屏幕左边不消失。

**原因有三层**：

1. 清理全靠模型自觉——提示词让它在结束时 `phone_display action=destroy`，但**被中途停止时它根本来不及执行**；
2. 执行器（`sdcard-watcher.sh`）收尾时只写 status/result，**没做任何清理**；
3. daemon 的 `hudHide()` 用内部 `hudOn` 标志短路，而悬浮球也可能是 `attach.sh`／手动拉起的，daemon 并不知道 → 认为"没开"，于是不关；
4. 悬浮球面板处于**展开**状态时，`setBallHidden()` 直接 return（早期为了不打断用户操作），所以球不会消失。

**修法**（四件事一起做，缺一不可）：

- `sdcard-watcher.sh` 增加 `cleanup_screens()`：`display destroy` 销毁全部后台屏 + `am stopservice` 直接停悬浮球；
  **任务开始前也调一次**，清掉上一次崩溃留下的屏（避免占编号）；
- `hudHide()` 不再看 `hudOn`，直接 `am stopservice`（幂等）；
- HUD 的 `setBallHidden(true)` 时若面板展开**先 collapse 再隐藏**；
- 成功、失败、被停止三条路径都走到同一个收尾点。

**实测**：任务运行中（1 块屏 + 悬浮球在跑）→ 触发「新指令覆盖」取消 → 状态 `cancelled`、后台屏 0、悬浮球服务 0。

## 18. 缩放把柄放右下角、横向拖——手指难受

最早把缩放手柄放在**右下角**、靠**左右拖**改宽度。实际用起来很别扭：手机要伸到屏幕角落，
再横着划；而且"把手在底边、却左右拉"方向跟视觉不一致。

**改成**：底栏正中间一条**横向短把柄**，**上下拉**——上拉缩小、下拉放大。

- 手指就在底边附近，距离固定（底栏中心），而且拇指够得到；
- 方向跟视觉一致：底边跟着手指上下走；
- 宽度变化 = `dy / 画面宽高比`，所以底边位移**精确等于手指位移**（实测上拉 200px，底边就上移 201px）；
- 底栏两侧仍可拖动整块面板；中央命中区 96dp×38dp（含底栏上方 12dp），中间画面只剩 12dp 不可注入；
- 底栏从 22dp 加到 26dp，文字改成左右对齐（中间让位给把柄），超长自动省略。
