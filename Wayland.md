# Wayland 说明

Minecraft 1.21.1 在 Linux 上使用 **GLFW** 窗口后端（26.3 起才是 SDL；这里不是）。GLFW 选哪个视频驱动
由环境决定，mcctl 不控制它；同一个实例可以在 X11/Xwayland 和原生 Wayland 之间切换。

## 1. 指针 warp（`mouse goto` 的物理部分）

- X11 / Xwayland：`GLFW.glfwSetCursorPos` 走 `XWarpPointer`，**物理指针一定移动**；
  mcctl 随后反射同步 `MouseHandler#xpos/ypos`，同一请求里紧接着的 `mouse left` 用新坐标。
- 原生 Wayland：GLFW 不支持移动指针（没有 `zwp_pointer_warp_v1` 之类的实现），
  `glfwSetCursorPos` 是空操作。mcctl 仍然把目标坐标同步进 `MouseHandler`，所以
  `mouse goto` 之后的 `/ctl/mouse` 和同一请求里的点击都按目标坐标执行，**只是物理指针不动**。
- 因此 mcctl 不维护额外的“逻辑光标”状态：`/ctl/mouse` 报告的始终是游戏自己记录的位置，
  不会出现“读回和实际点击不一致”的第二套坐标。

## 2. 指针在窗口外

GLFW 只在指针位于窗口内容区时投递 motion 事件；指针移出窗口后，`MouseHandler#xpos/ypos`
停在上一个窗口内坐标。`/ctl/mouse` 仍然输出与 26.3 相同的 5 个字段（光标/缩放/窗口/GUI/界面），
**不会额外报“不在窗口内”或“抓取”**：这些字段只描述坐标与界面，不代表某个动作能不能做。

界面里需要重新定位时用 `mouse goto`：它把目标坐标夹到窗口范围内、同步
`MouseHandler#xpos/ypos` 并调用 `Screen#mouseMoved`，同一请求里紧接着的点击按目标位置生效；
X11 下物理指针会被拉回窗口内，原生 Wayland 下拉不回来。

## 3. 世界里与界面里

- 世界里鼠标被游戏抓走，光标被窗口后端停在窗口中心，`mouse goto` 不生效（转视角用 `mouse move`）；
- 界面开着时 `mouse goto` / `mouse move` 操作自由光标，坐标与 `/ctl/prtsc` 截图同一套窗口像素。

## 4. 自测

```bash
# 界面开着（例如 esc 打开暂停菜单）
curl http://127.0.0.1:3420/ctl/mouse
curl -X POST --data-binary 'mouse goto 325 123' http://127.0.0.1:3420/ctl
curl http://127.0.0.1:3420/ctl/mouse                         # X11 下应读回 325.0 123.0
curl -X POST --data-binary 'mouse move +50 +30' http://127.0.0.1:3420/ctl
curl http://127.0.0.1:3420/ctl/mouse                         # 读回 375.0 153.0
curl -X POST --data-binary 'mouse left' http://127.0.0.1:3420/ctl
```

X11 下物理指针是否移动可以直接对比 warp 前后的 `xdotool getmouselocation`；
原生 Wayland 下物理指针不动是 GLFW 的限制，以 `GET /ctl/mouse` 的读数为准。
