# mcctl — Minecraft 客户端远程控制模组（NeoForge / Minecraft 1.21.1）

把控制接口挂在 **MGHttpdProvider** 的共享 HTTP 服务（`127.0.0.1:3420`）的 `/ctl` 前缀下：

* `GET /ctl/` → 返回完整使用说明
* `POST /ctl/` → 用纯文本命令操作游戏（按键、鼠标、视角、滚轮）
* `GET /ctl/prtsc` → 截取当前游戏画面，直接返回 PNG 图片
* `GET /ctl/mouse` → 当前鼠标光标位置（窗口像素 + GUI 缩放坐标，纯文本）

`GET http://127.0.0.1:3420/` 由 MGHttpdProvider 提供，列出当前挂载的所有 endpoint（mcctl、AdvancedInfoFetcher …）。
HTTP 服务、路由和关游戏时的收尾都由 MGHttpdProvider 负责，本模组只注册自己的前缀。

命令在主线程（渲染线程）执行，走的是原版输入管线（`KeyMapping` / `Screen` 事件），
不抢占真实键鼠，也不会被反作弊当成外挂注入（这是客户端本地模组）。

```
curl -X POST --data-binary 'W 100'              http://127.0.0.1:3420/ctl
curl -X POST --data-binary 'W+Ctrl 100'         http://127.0.0.1:3420/ctl
curl -X POST --data-binary 'mouse left'         http://127.0.0.1:3420/ctl
curl -X POST --data-binary 'mouse move +30 -80' http://127.0.0.1:3420/ctl
curl -X POST --data-binary 'mouse goto 325 123' http://127.0.0.1:3420/ctl   # 光标移到像素坐标
curl -X POST --data-binary 'mouse mid'          http://127.0.0.1:3420/ctl
curl -X POST --data-binary 'delay 80 W 50'      http://127.0.0.1:3420/ctl
curl -o shot.png http://127.0.0.1:3420/ctl/prtsc    # 截图（PNG）
curl http://127.0.0.1:3420/                         # 当前可用的 endpoint（MGHttpdProvider）
curl http://127.0.0.1:3420/ctl/mouse                # 当前光标位置
```

## 命令语法

| 命令 | 说明 |
| --- | --- |
| `<按键> [时长ms]` | 按住按键，到时松开（默认 50ms） |
| `<按键>+<按键>+... [时长ms]` | 同时按住多个键，例如 `W+Ctrl 100` |
| `mouse left\|right\|mid [时长ms]` | 鼠标左/右/中键（默认 50ms） |
| `mouse move <dx> <dy>` | 相对移动鼠标/视角（像素；+右 +下，-左 -上） |
| `mouse goto <x> <y>` | 把光标移到窗口像素坐标（`GET /ctl/mouse` / 截图那套坐标；界面开着时才有意义） |
| `mouse scroll <数值>` | 滚轮（正数向上） |
| `delay <ms> <命令>` | 收到请求后先等 `ms` 毫秒再执行 |
| `release` | 立刻松开所有按键/鼠标 |
| `chat <文本>` | 发一条普通聊天消息（`/` 开头则当指令发送） |
| `type <文本>` | 往当前聚焦的文本框里逐字打字（目前主要是聊天框），文本里的 `\n` 表示回车 |
| `typeEnter` | 在文本框里按回车（发送聊天框内容） |

* 大小写不敏感，`W` = `w`，`esc` = `ESC` = `Escape`。
* 一个 POST 里可以写多行（或用 `;` 分隔），**严格按顺序执行**：下一行在上一行结束后才开始。
* 时长上限 600000ms；`delay` 上限相同。`//` 开头的行是注释。

### 打字 `type` / `typeEnter`

```bash
curl -X POST --data-binary 'T 50'         http://127.0.0.1:3420/ctl   # 先打开聊天框
curl -X POST --data-binary 'type hello'   http://127.0.0.1:3420/ctl   # 打进聊天框
curl -X POST --data-binary 'typeEnter'    http://127.0.0.1:3420/ctl   # 发送
curl -X POST --data-binary 'type hi\n'    http://127.0.0.1:3420/ctl   # 打字并回车（\n = ENTER）
curl -X POST --data-binary $'T 50\ntype hi\ntypeEnter' http://127.0.0.1:3420/ctl   # 一个请求走完
```

* 字符走原版的 `Screen#charTyped`（`CharacterEvent`），不是键码，所以不受键盘布局影响。
* 只有**聚焦的 `EditBox`** 能接收：聊天框可以；铁砧命名、告示牌、书与笔**不支持**（它们不是 `EditBox`，
  短期内也不打算支持）。创造模式背包的搜索框会被当成普通文本框接受。
* 没有可输入的文本框时返回 **400**（`type failed: no focused text box ...`）。
* 含 `type`/`typeEnter` 的请求会**同步执行完再返回**（其余请求仍是"排队后立刻返回"），
  这样失败能直接反映成 HTTP 状态。

### 聊天框开着时的按键路由

每次请求都**现读**当前界面状态，模组不缓存"聊天框是否打开"：

| 输入 | 行为 |
| --- | --- |
| `type` / `typeEnter` | 打进聊天框 |
| `E` / `Q` / `1`~`9` | **先关掉聊天框**，再执行打开背包 / 丢弃 / 切快捷栏（原版在界面开着时会跳过 `handleKeybinds()`） |
| `BACKSPACE` 方向键 `ENTER` `TAB`… | 仍然作用于聊天框（编辑/发送/补全） |
| `ESC` | 关掉聊天框 |
| `W` `A` `S` `D` `SPACE` `SHIFT`… | **不关聊天框**，直接控制游戏（可以边开着聊天框走路） |
| `mouse move` / `left` / `right` / `scroll` | 直接作用于世界（聊天框不吃鼠标） |

其余界面（背包、箱子、工作台、熔炉…）的行为不变：按键/鼠标照旧转发给该界面。

> **Baritone 支持已迁移到独立模组 [MGBaritoneConnector](https://github.com/MineAgent/baritone-connector)**：
> 它挂在同一个 3420 服务的 `/bt` 前缀下，`POST /bt/` 执行 Baritone 命令；mcctl 不再提供 `bt`/`#`。

### 支持的按键

* 字母 `A`–`Z`，数字 `0`–`9`（`1`–`9` 对应物品栏 1–9 格）
* 功能键 `F1`–`F12`（`F3` 切换调试信息）
* 修饰键 `SHIFT` `CTRL` `ALT`（也可写 `LSHIFT` `RSHIFT` `LCTRL` `RCTRL` `LALT` `RALT`）
* `SPACE` `TAB` `ENTER` `BACKSPACE` `ESC` `UP` `DOWN` `LEFT` `RIGHT`
  `PAGEUP` `PAGEDOWN` `HOME` `END` `INSERT` `DELETE` `CAPSLOCK` `NUMLOCK`
  `MINUS` `EQUAL` `COMMA` `PERIOD` `SLASH` `SEMICOLON` `APOSTROPHE`
  `LBRACKET` `RBRACKET` `BACKSLASH` `GRAVE` `KP_0`–`KP_9` `KP_ADD` 等

### 返回

| 状态码 | 含义 |
| --- | --- |
| 200 | `{"ok":true,"queued":<队列长度>,"actions":["W 100"]}` |
| 400 | 语法错误（文本里会指出第几行） |
| 409 | 游戏客户端还没启动 |
| 413 | 请求体过大（>64KB） |
| 500 | 内部错误 |

### 截图接口 `GET /ctl/prtsc`

```bash
curl -o shot.png http://127.0.0.1:3420/ctl/prtsc
```

* 返回 `200 image/png`（游戏窗口原始分辨率，不缩放），同时带 `Content-Disposition: inline`。
* 别名：`/ctl/screenshot`、`/ctl/prtsc.png`、`/ctl/screenshot.png`；`HEAD` 也可以（只回状态和类型）。
* 实现和游戏内 `F2` 用的是同一套取帧逻辑（`Screenshot.takeScreenshot` + `NativeImage`），
  但**不会**往 `screenshots/` 目录写文件——PNG 直接通过 HTTP 返回。
* 失败时：`409`（客户端没起来）、`500`（取帧超时/失败，文本里有原因）。

> **已移除 `GET /mods`**：模组列表功能删掉了。想知道装了哪些 endpoint，看 MGHttpdProvider 的
> `GET http://127.0.0.1:3420/`（它列出所有已挂载的 endpoint）。

> **玩家信息（坐标/方位/背包）在独立模组** [AdvancedInfoFetcher](https://github.com/MineAgent/AdvancedInfoFetcher)：
> 挂在同一个 3420 服务的 `/aif` 前缀下，`GET http://127.0.0.1:3420/aif/info` 返回坐标/方位/背包/副手/盔甲。

### 鼠标位置接口 `GET /ctl/mouse` 与 `mouse goto`

```bash
curl http://127.0.0.1:3420/ctl/mouse
curl -X POST --data-binary 'mouse goto 325 123' http://127.0.0.1:3420/ctl
```

`GET /ctl/mouse`（别名 `/ctl/cursor`、`/ctl/mouse.txt`）返回 `200 text/plain`，每行 `<字段>：<值>`：

```
光标：325.0 123.0      # 窗口像素坐标，和 /prtsc 截图、mouse move 的位移同一坐标系
缩放：162.5 61.5       # GUI 缩放坐标（Screen 事件用的那套）
窗口：854x480          # 窗口像素尺寸
GUI：427x240           # GUI 缩放尺寸
界面：CraftingScreen   # 当前打开的界面类名；无 = 在世界里
```

* 这里就是 **Fabric 2.0.0 的 5 个字段**，没有额外的“抓取/可不可用”字段：mcctl 的能力不依赖
  鼠标是否被原版抓走，注入走 `KeyMapping`/`Screen`，无焦点长按破坏由 `SyntheticInput` +
  `MinecraftMixin` 兜住。失败时请看 HTTP 状态码和正文，不要凭某个状态字段猜。
* `光标` 就是**游戏自己记录的位置**（`MouseHandler#xpos/ypos`），mcctl 不维护影子坐标。
  1.21.1 用 GLFW：X11/Xwayland 下 `mouse goto` 调 `GLFW.glfwSetCursorPos` 会真的移动物理指针，
  鼠标位置从这里读回来就是准确的。
* 已知限制：指针移出窗口后 GLFW 不再投递 motion，`xpos/ypos` 会停在上一个窗口内坐标；界面里重新
  定位请用 `mouse goto`（它会同步并重新播种位置）。这是 1.21.1 后端的行为，不额外占用字段。
* `mouse goto` 之后会同步 `MouseHandler#xpos/ypos` 并调用当前 `Screen#mouseMoved`，所以悬停高亮和
  紧随其后的点击都立即使用新坐标。
* **界面开着时** `mouse goto <x> <y>` 把光标放到窗口像素坐标，可以直接对着 `/ctl/prtsc` 截图量出来的
  位置点：`mouse goto 325 123` + `mouse left` 可以放在同一个请求里。
* **在世界里**（没有界面）窗口后端把光标收走、停在窗口中心，`mouse goto` 不生效（转视角要用
  `mouse move`），`/ctl/mouse` 报告的只是窗口中心。**这跟窗口有没有焦点无关**。
* 原生 Wayland 下 GLFW 本身不支持移动指针：位置会照常同步，同一请求里的点击仍落在目标坐标，
  只是物理指针不动。X11/Xwayland（本仓库的测试环境）不受影响。
* 坐标会被夹到窗口范围内（`0..窗口-1`）。
* 一次请求里只放一个光标移动：位置回传是异步的，同一 tick 里的第二次 warp
  在 Xwayland 下会丢。`mouse goto` + `mouse left`（同一请求）没问题，两个移动叠在一起不要写。
* **手点 GUI 只是兜底手段**：界面按钮优先 `TAB`/`ENTER`，格子操作优先 Craft Command 的
  `/craft` `/furnace` `/chest` `/inventory`。`/ctl/mouse` + `mouse goto` 是在**没有 Craft Command** 时才用的。
* **长按左键破坏方块与窗口焦点无关**：窗口没有焦点时 `mouse left <时长>` 一样会持续破坏
  （`时长` 要大于该方块用当前工具的破坏时间）。

## 命令行工具

仓库里带了一个薄封装脚本 `mcctl`（内部就是 curl）：

```bash
./mcctl W 100
./mcctl mouse move +30 -80
./mcctl delay 80 W 50
./mcctl help                    # 打印完整说明
./mcctl prtsc                   # 截图，存成 mcctl-<时间戳>.png
./mcctl prtsc shot.png          # 截图到指定文件
./mcctl mousepos                # 当前光标位置 (GET /ctl/mouse)
./mcctl -f script.txt           # 每行一个请求，顺序执行
./mcctl -r 'W 20;mouse left'    # 一个请求里多条命令
MCCTL_URL=http://127.0.0.1:3420/ctl ./mcctl F3
```

## 构建

需要 JDK 21（Minecraft 1.21.1 / NeoForge 21.1 要求）。构建用
[ModDevGradle](https://projects.neoforged.net/neoforged/moddevgradle) + NeoForge `21.1.268`，
版本号在 `gradle.properties` 里。

```bash
./gradlew build          # 产物: build/libs/mcctl-1.0.0.jar
./gradlew runClient      # 直接启动带模组的开发客户端
```

安装：把 `build/libs/mcctl-1.0.0.jar` **和 [MGHttpdProvider](https://github.com/MineAgent/HttpdProvider) 的 NeoForge 版 jar**（`httpdprovider-1.0.0.jar` 或更高，必需）一起丢进 `.minecraft/mods/`。
provider 的 API 只在编译期用到（`compileOnly libs/httpdprovider-1.0.0.jar`），不会打进 mcctl 的 jar。
启动后日志里会出现：

```
MGHttpdProvider listening on http://127.0.0.1:3420
registered /ctl (mcctl — 客户端远程控制 ...)
```

## 实现要点（Minecraft 1.21.1）

| 需求 | 实现 |
| --- | --- |
| 按键 | `Keys` 把命令里的键名映射到 GLFW 键码（`ESC=256`、`F3=292`…），世界里的按键走 `InputConstants.Type.KEYSYM.getOrCreate(code)` + `KeyMapping.click/set`；转发给界面时用 1.21.1 的 `Screen#keyPressed(code, 0, 0)` / `keyReleased(code, 0, 0)` |
| 鼠标按键 | `InputConstants.Type.MOUSE.getOrCreate(button)` + `KeyMapping` 路径（左键=攻击、右键=使用、中键=选取方块）；界面事件用 `Screen#mouseClicked/mouseReleased(x, y, button)`，坐标与 `MouseHandler#onPress` 一样换算成 GUI 缩放坐标 |
| 长按左键破坏（无焦点） | 原版 `Minecraft#handleKeybinds()` 只在 `MouseHandler#isMouseGrabbed()` 为真时调用 `continueAttack`，而抓取只在窗口有焦点时才发生；`MinecraftMixin` 用 `@Redirect` 把这一处判定改成「已抓取 **或** mcctl 正按住左键」（`SyntheticInput`），所以窗口没有焦点也能持续破坏。其余原版条件（无界面、`keyAttack.isDown()`）不变 |
| 鼠标移动 | 复刻 `MouseHandler#turnPlayer` 的灵敏度公式后调用 `Entity#turn`（1.21.1 只有 Y 轴反转选项，X 轴按原版不反转） |
| 滚轮 | 界面打开时 `Screen#mouseScrolled`，否则反射调用 `MouseHandler#onScroll(long, double, double)` |
| `esc` | 有界面时转发给界面（`Screen#keyPressed` 会返回上一级），否则 `Minecraft#pauseGame` |
| 全局键 | 1.21.1 的 `Minecraft` 没有公开的 `handleGlobalKeyPress`，按原版 `KeyboardHandler` 的语义单独处理：F11 全屏（尊重改键）、F2 截图（`Screenshot.grab` 写 screenshots 目录）、F1 隐藏 GUI、F3 调试信息（`Minecraft#getDebugOverlay().toggleOverlay()`） |
| 打开界面时 | 键盘/鼠标事件转发给当前 `Screen`，所以在背包里也能点格子、按 `E` 关闭 |
| `/ctl/prtsc` 截图 | `Screenshot.takeScreenshot(minecraft.getMainRenderTarget())` 直接返回 `NativeImage`，`asByteArray()` 在内存里编码成 PNG（1.21.1 不再需要临时文件） |
| `/ctl/mouse` | 在渲染线程读 `MouseHandler#xpos/ypos`，换算 GUI 缩放坐标，加 `Window` 尺寸与当前 `Screen` 类名；固定 5 个字段，与 26.3 一致，不维护额外状态 |
| `mouse goto` | `GLFW.glfwSetCursorPos(window.getWindow(), x, y)` 移动真实指针 → 反射同步 `MouseHandler#xpos/ypos` → `Screen#mouseMoved`；同一请求里紧接着的点击立即使用新位置 |
| 挂载 | `HttpdProvider.register("/ctl", ...)`（MGHttpdProvider 的 API，`compileOnly libs/httpdprovider-1.0.0.jar`）；HTTP 服务、`GET /` 索引和关游戏时的退出处理都在 provider 里 |

线程模型：HTTP 线程 → 单线程队列（保证顺序）→ `Minecraft.execute()` 到渲染线程执行输入。

## 目录

```
src/main/java/com/example/mcctl/
  McCtlClientMod.java    NeoForge 客户端入口 (@Mod)，把 /ctl 注册到 MGHttpdProvider
  ControlEndpoint.java   /ctl 前缀下的 endpoint（说明 / 命令 / 截图 / 光标）
  CommandParser.java     命令解析（纯 Java，可脱离游戏测试）
  Action.java            解析结果
  CommandRunner.java     单线程顺序执行 + 计时
  InputExecutor.java     输入抽象
  McInputExecutor.java   把动作变成真实游戏输入（GLFW 光标 + 1.21.1 原语事件）
  Keys.java              按键名 → GLFW 键码，保持无 Minecraft 依赖
  SyntheticInput.java    mcctl 正用合成事件按住的按钮（给 mixin 用）
  mixin/
    MinecraftMixin.java   无窗口焦点时让 handleKeybinds 继续破坏方块
  Help.java              GET /ctl/ 返回的使用说明
tools/VerifyServer.java    脱离游戏验证 HTTP + 解析层（假执行器）
tools/KeyMapCheck.java     纯 JVM 检查按键名/别名/鼠标键表
mcctl                      命令行封装脚本
Wayland.md                 Wayland 下 GLFW 的光标限制与自测步骤
```

## 验证情况

**已经在真实游戏里跑通**：Minecraft 1.21.1 + NeoForge 21.1.268（Linux，无头 Xvfb `:99` +
Mesa llvmpipe，GLFW/GLX），游戏目录 `.minecraft/versions/1.21.1-NeoForge`，
`--quickPlaySingleplayer test` 直接进单人存档；`httpdprovider-1.0.0.jar` 和 `mcctl-1.0.0.jar`
放在 `mods/`。

### 实测（2026-12-08）

| 测试 | 结果 |
| --- | --- |
| 启动 | 日志出现 `MGHttpdProvider listening`、`registered /ctl`；`127.0.0.1:3420` 监听 |
| 窗口标题 | `Minecraft NeoForge* 1.21.1 - 单人游戏 - 3420`（后缀由 provider 的 mixin 加） |
| `GET /` | 200，索引里列出 `/ctl` 的四个 endpoint |
| `GET /ctl/` | 200，完整中文说明（标题为 NeoForge / 1.21.1） |
| `POST /ctl/` | `W 100` → 200 `{"ok":true,"queued":1,"inWorld":true,"actions":["W 100"]}` |
| `GET /ctl/prtsc` | 200 `image/png`，854x480（窗口原生分辨率） |
| `GET /ctl/mouse` | 世界里 `427.0 240.0` / 缩放 `213.5 120.0`；暂停界面 `界面：PauseScreen` |
| `mouse goto` | 窗口在 (213,120)，`goto 100 100` 后 `xdotool getmouselocation` 为 (313,220)：物理指针真的移动；读回 `100.0 100.0` / 缩放 `50.0 50.0` |
| GUI 点击 | `mouse goto` + 同请求 `mouse left` 点中「回到游戏」「保存并退回到标题屏幕」「退出游戏」，界面依次变回世界 / TitleScreen |
| `E` | 打开/关闭 `CreativeModeInventoryScreen`；界面里 `mouse goto` 的悬停 tooltip 正常 |
| 视角 | `mouse move +300 0` 后截图画面明显旋转（灵敏度公式生效） |
| 打字/聊天 | `T` + `type hello mcctl` + `typeEnter` → 聊天栏出现 `<DSH> hello mcctl`；`chat /gamemode survival`、`chat /give`、`chat /tp` 都执行成功 |
| `F3` | 调试信息开/关；`F2` 按原版写入 `screenshots/2026-12-08_00.41.46.png`；`F1` 隐藏 HUD |
| 无焦点长按破坏 | X 焦点移到 root（窗口失焦、无界面），生存模式 + 钻石镐，`mouse left 2000` 把脚下的石头打掉（F3 目标方块从 y=60 变成 y=59，玩家随之落下）；导出的 `Minecraft.class` 里能看到 `redirect$...$mcctl$continueSyntheticAttack`，确认 `MinecraftMixin` 生效 |
| 正常退出 | 从暂停菜单退回标题屏幕再「退出游戏」：退出码 `0`，`3420` 关闭，`crash-reports/` 不新增（连续三次） |

`GET /ctl/mouse` 已与 Fabric 2.0.0 对齐：固定 **5 行**（光标 / 缩放 / 窗口 / GUI / 界面），
没有 `抓取` 字段；本次重新实机确认世界和暂停界面各 5 行、顺序一致。

关于退出：1.21.1 的 `Main` 在 `Minecraft.run()` 返回后会调用 `Minecraft.stop()`、`Minecraft.destroy()`，
`destroy()` 里直接 `System.exit(0)`，所以正常 quit 由原版结束进程，provider 的 shutdown hook 负责停服务；
`ClientExitWatcher`（日志里的 `client exited, stopping the HTTP server`）在这条路径上往往来不及打印。
验收以「退出码 0、端口释放、`crash-reports/` 不新增」为准。

### 离线验证

* **解析层 + HTTP**：`tools/VerifyServer.java`（假执行器）通过——键位、鼠标、`mouse goto`、`delay`、
  多行脚本、`chat` 以及错误输入全部符合预期；GET 说明 / POST 执行 / `/ctl/mouse` / 400 / JSON / 命令顺序都验过。
* **键位表**：`tools/KeyMapCheck.java` 纯 JVM 通过——104 个键名、36 个别名、3 个鼠标键；样本
  `W=87 ESC=256 F3=292 ENTER=257`（GLFW 键码）。
* **编译**：JDK 21 对 1.21.1 官方名 jar + NeoForge 21.1.268 运行期 jar 全量编译通过。

### 构建说明

`./gradlew build` 已实测通过（Gradle 9.2.0 / JDK 21 / ModDevGradle 2.0.141），产物是
`build/libs/mcctl-1.0.0.jar`（另有 `-sources.jar`）；上面的实机验证就是装这两个 Gradle 产物跑的。

本机直连 `maven.neoforged.net` 会被 DNS 污染/重置，这次构建临时用了 BMCLAPI 镜像 + 本地 SOCKS 代理；
仓库里的 Gradle 配置仍是标准的，网络正常的机器直接 `./gradlew build` 即可。

已知限制：

* 打字（`type` / `typeEnter`）只支持**聚焦的 `EditBox`**：聊天框可以，**铁砧命名、告示牌、书与笔不支持**
  （它们不是 `EditBox`，要逐界面特判）。没有可输入的文本框时返回 400。
* `type` 只认一个转义 `\n`（回车），其余反斜杠按字面处理。
* `F3` 单独按可以切换调试信息，但 `F3+X` 组合键（如 `F3+G` 区块边界）不生效——原版这段逻辑在
  私有的 `KeyboardHandler` 里，本模组只复刻了 F1/F2/F3/F11 的开关行为。
* 游戏内滚轮走反射调用 `MouseHandler#onScroll`；若将来版本改名，`mouse scroll` 会静默失效（其他命令不受影响）。
* `mouse goto` 靠 `GLFW.glfwSetCursorPos` + 反射写 `MouseHandler#xpos/ypos`；反射失败时逻辑坐标仍会同步，
  只是游戏内部的悬停高亮可能滞后。X11/Xwayland 下物理指针一定移动。
* **原生 Wayland**：GLFW 不支持移动指针，`mouse goto` 只同步坐标、点击按目标位置生效，物理指针不动
  （见 [`Wayland.md`](Wayland.md)）。
* 界面里的相对移动 `mouse move` 依赖窗口后端的光标回调；Xwayland 下 warp 不保证产生回调，所以 GUI 定位请用
  绝对坐标的 `mouse goto`，一次请求只放一个光标移动。
* **本轮未实测**：滚轮（实现与 26.x 相同，走 `MouseHandler#onScroll` 反射）、F11 全屏、
  `mouse goto` 的边界夹取、多显示器/缩放比例不同的桌面；逻辑都对着 1.21.1 的 `javap` 核对过，但仍需实机过一遍。
* **其它平台与 NeoForge 版本未测试**：本轮只验证了 Linux/X11 + NeoForge 21.1.268 / MC 1.21.1；
  Windows 的 DPI 缩放、macOS 的坐标原点与 Retina 缩放都可能让「窗口像素」需要复核。

## 版本

* **1.0.0（NeoForge 1.21.1）** — 首个 NeoForge 版本：从 Fabric 版 mcctl 2.0.0 移植，
  输入层、聊天路由、截图、无焦点长按破坏等行为保持一致，`/ctl/mouse` 固定 5 字段。
  装载器换成 NeoForge（`@Mod(dist = CLIENT)` + `META-INF/neoforge.mods.toml`），JDK 21。
  Fabric 上游的版本历史见 [MineAgent/mcctl](https://github.com/MineAgent/mcctl)。

## 安全说明

服务只绑定 `127.0.0.1`，仅本机可访问；没有鉴权（本机任何时候都能用 `curl` 控制游戏），
如果不需要请删除模组或关闭游戏。请求体上限 64KB，命令队列串行执行。

## 许可证

LGPL-3.0-only（GNU Lesser General Public License v3.0）：
完整文本见 [`LICENSE`](LICENSE)（LGPL-3.0），其中引用的 GPL-3.0 见 [`LICENSE.GPL-3.0`](LICENSE.GPL-3.0)；
所有源码文件头部标有 `SPDX-License-Identifier: LGPL-3.0-only`。
