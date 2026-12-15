# Pi-VScreen · 安卓后台虚拟屏扩展

> 给 Pi 装一块「看不见的第二块屏幕」：AI 在后台虚拟屏里启动、点击、滑动、输入、读控件树、抓图，你的主屏照常用。零 APK 改动，只要 Shizuku。

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Android 11+](https://img.shields.io/badge/Android-11%2B-3DDC84)
![Shizuku](https://img.shields.io/badge/privilege-Shizuku%20%2F%20uid%202000-7C4DFF)
![Pi extension](https://img.shields.io/badge/Pi-extension-8A2BE2)
![zero APK changes](https://img.shields.io/badge/APK%20changes-zero-success)

**仓库地址**：https://github.com/heikeyangle-code/pi-vscreen

Pi-VScreen 是给 [Pi Android](https://github.com/heikeyangle-code/pi-android) 用的 **Pi 扩展**，扩展内置一整套控机层（Java 守护进程 + TypeScript 工具），通过 Shizuku 以 shell（uid 2000）身份运行，**不修改 Pi 的 APK / 源码 / Manifest**，也不需要额外安装任何 App。

- **后台模式**：独立虚拟屏（默认 1080×2400 @420dpi），操作其他 App，不抢焦点、不碰主屏；悬浮小窗实时预览。
- **前台模式**：显式 `mode:"foreground"` 时操作真实屏幕（display 0），看得见、可随时接管，适合让 Pi 操作 Pi 自己或需要用户盯着的场景。
- **无障碍控件树**：shell 身份直连 `UiAutomation`，**不需要用户去系统设置开启无障碍服务**；节点带 ref 指纹，过期自动拒绝。
- **直接注入**：`InputManager.injectInputEvent` + `displayId`，不是每次 spawn `input` 命令。
- **缓存帧**：`ImageReader` 常驻缓存最新帧 + JPEG 缓存 + 区域裁剪 + 20fps 限速，界面静止也能秒出图。
- **闭环等待**：`waitText` / `waitChange` / `waitIdle`，批量 `act` 一次调用完成多步操作并返回无障碍节点结果（默认不带截图，需要时传 `screenshot:true`）。

---

## 截图

| 后台虚拟屏操作 X（马斯克主页） | 后台运行 + 悬浮预览 + 前台设置 |
| :---: | :---: |
| ![background](docs/images/background-x.jpg) | ![preview over settings](docs/images/preview-over-settings.jpg) |
| **前台模式操作真实屏幕（系统设置）** | **悬浮预览：实时缩略图 + 关闭按钮** |
| ![foreground](docs/images/foreground-settings.jpg) | 右上角 `✕` 关闭 / 拖动移动 / 单击切换 420↔240 大小，位置大小自动记忆 |

> 上图为真机实测截屏：后台虚拟屏在 X 的马斯克主页滚动，主屏正常显示设置界面 + 悬浮预览窗。

---

## 性能实测（Redmi K40 Pro · HyperOS 2 / Android 14）

在本机反复实测，控机链路处于目前手机端方案的第一梯队：

| 操作 | 实测耗时 | 说明 |
|---|---:|---|
| 后台 `launch`（系统设置 / X） | **27–82 ms** | `ActivityTaskManager.startActivityAsUser + setLaunchDisplayId`，失败回退 `am start` |
| 前台 `launch` | **29–49 ms** | 同一 ATM 通道，带 `displayId=0` |
| 无障碍点击（by text/desc/ref） | **25–50 ms** | 直接节点动作，非坐标猜测 |
| 原始注入 tap | **37–47 ms** | `injectInputEvent` 单次注入 <10ms（含调用往返） |
| `observe`（节点 + 720px JPEG） | **40–160 ms** | 预热后；命中 JPEG 缓存约 10–35 ms；扁平节点快照单独 `nodes` 热路径 16–28 ms |
| `screenshot`（540px） | **35–40 ms** | 帧缓存 + JPEG 缓存 |
| 后台 `waitChange` | **50–300 ms** | 事件驱动帧版本 + 16×16 亮度签名 |
| 前台 `waitChange` | **150–300 ms** | `ScreenCapture` 硬件截图轮询 |
| 后台滑动 300ms | **~250–320 ms** | 路径插值 + 直接注入 |

相比「每次 spawn 进程 + 抓 PNG + 坐标点击」的朴素方案：抓帧从 ~340ms 且静止时失败，降到缓存帧 40–160ms 且永远有图；点击从坐标猜测升级为无障碍节点动作 + stale 校验；并新增 `waitText` / `waitChange` / `waitIdle` 闭环等待。现在是**常驻服务 + 直接注入 + 缓存帧 + 控件树 + 闭环等待**的完整架构。

---

## 架构

```
Pi 会话
  └─ Pi 扩展 pi-vscreen.ts（vscreen 工具 + /vscreen 命令）
       │  1. 首次使用：gzip 分块把 pi-vscreen.dex 推到 /data/local/tmp/pi-vscreen/
       │  2. app_process 以 shell uid 2000 启动常驻守护进程 PiVScreen
       │  3. 所有操作走 127.0.0.1:7811 + X-Token 鉴权 HTTP
       ▼
PiVScreen 守护进程（aether.vscreen.PiVScreen）
  ├─ DisplayManager.createVirtualDisplay（TRUSTED 失败自动降级）
  ├─ ImageReader 最新帧缓存 + JPEG 缓存 + 区域裁剪 + 20fps 限速
  ├─ InputManager.injectInputEvent（tap / swipe / 路径 / longPress / key）
  ├─ ActivityTaskManager.startActivityAsUser（ATM 启动，校验落屏）
  ├─ 悬浮预览：自绘 View + TYPE_APPLICATION_OVERLAY（无 TextView/主题依赖）
  └─ 子进程 UiAgentMain（app_process，shell 身份）
       └─ UiAutomation：无障碍树 / 节点指纹 / 点击 / SET_TEXT 读回
```

### 双重安全边界

- **后台模式默认拒绝 display 0**：所有输入、树读取、截图只作用于自己创建的虚拟屏。启动后还会检查任务确实落在虚拟屏上，否则报 `APP_MOVED_TO_PHONE`。
- **不打断用户正在看的 App**：如果目标 App 在主屏可见，后台启动直接返回 `APP_IN_USE_ON_MAIN`，不会 force-stop 用户的任务。
- **前台模式必须显式开启**：只有 `mode:"foreground"` 才会操作真实屏幕。
- **IME HIDE**：虚拟屏禁止软键盘弹出，不抢主屏焦点。
- **节点指纹**：ref 带节点指纹，界面变化后旧 ref 自动报 stale，不会点错位置。

---

## 安装

1. 手机装好 [Pi Android](https://github.com/heikeyangle-code/pi-android)，并让 **Shizuku** 运行、授权给 Pi。
2. 在 Pi Android 的 **设置 → 设备能力** 里打开 **「Shizuku 设备 Shell」**。
3. 把这个仓库链接直接发给 Pi，让它自己装：

   **https://github.com/heikeyangle-code/pi-vscreen**

Pi 会自动完成扩展安装并重载，之后直接用 `vscreen` 工具即可。

<details>
<summary>手动安装（可选）</summary>

```bash
pi install git:github.com/heikeyangle-code/pi-vscreen@main
```

或者把 `pi-vscreen.ts` 和 `pi-vscreen.dex` 复制到 `~/.pi/agent/extensions/`，然后 `/reload` 或新开会话。

</details>

---

## `vscreen` 工具

### 通用参数

| 参数 | 说明 |
|---|---|
| `action` | `status` / `start` / `launch` / `observe` / `screenshot` / `nodes` / `act` / `apps` / `clip` / `preview` / `close` |
| `mode` | `background`（默认，虚拟屏）/ `foreground`（真实屏幕 display 0） |

### 常用动作

```js
// 后台模式：打开 X 马斯克主页
vscreen({ action: "launch", package: "com.twitter.android", uri: "https://x.com/elonmusk" })

// 一次观察：无障碍节点树 + JPEG 截图
vscreen({ action: "observe", quality: 75, maxWidth: 720, maxNodes: 80 })

// 批量操作 + 闭环等待，默认结束后自动附带一次节点观察（不截图；若节点为空/失败会自动补截图；也可传 screenshot:true 强制附图）
vscreen({
  action: "act",
  steps: [
    { type: "swipe", x1: 540, y1: 1900, x2: 540, y2: 800, durationMs: 300 },
    { type: "waitChange", timeoutMs: 2000 },
    { type: "click", text: "回复" },
    { type: "waitText", text: "发布你的回复", timeoutMs: 2500 }
  ]
})

// 只取节点树，不截图（省 token / 纯控件操作）
vscreen({ action: "nodes", maxNodes: 120 })

// 局部放大截图（OCR/看清小字）
vscreen({ action: "screenshot", region: [0, 0, 1080, 600], maxWidth: 1080 })

// 悬浮预览开关
vscreen({ action: "preview", enabled: true })   // 显示并恢复自动预览
vscreen({ action: "preview", enabled: false })  // 隐藏并抑制自动弹出

// 前台模式操作真实屏幕
vscreen({ action: "launch", mode: "foreground", package: "com.android.settings" })
vscreen({ action: "observe", mode: "foreground", screenshot: false })
vscreen({
  action: "act",
  mode: "foreground",
  steps: [
    { type: "swipe", x1: 540, y1: 1900, x2: 540, y2: 800, durationMs: 300 },
    { type: "click", text: "WLAN" },
    { type: "waitText", text: "WLAN", timeoutMs: 2000 },
    { type: "key", key: "BACK" }
  ]
})

// 列出可启动 App / 剪贴板 / 状态 / 关闭
vscreen({ action: "apps", filter: "twitter" })
vscreen({ action: "clip", text: "要粘贴的文字" })
vscreen({ action: "status" })
vscreen({ action: "close" })
```

### `act` 步骤类型

| 类型 | 参数 | 说明 |
|---|---|---|
| `tap` | `x,y` | 直接注入点击 |
| `click` | `text` / `desc` / `rid` / `ref` / `x,y` | 优先无障碍节点点击；节点不可点时按中心坐标兜底（大容器且无文字会拒绝） |
| `longClick` | 同上 | 长按 |
| `swipe` | `x1,y1,x2,y2,durationMs` 或 `points` | 路径滑动（线性插值） |
| `longPress` | `x,y,durationMs` | 原地长按 |
| `scroll` | `direction, amount` | up/down/left/right，按屏幕比例 |
| `text` | `text, replace` | 当前焦点输入框：无障碍 `SET_TEXT` + 读回校验；失败降级剪贴板粘贴；再降级 `input text` |
| `setText` | `text` + (`ref`/`textSel`/`desc`/`rid`) | 指定节点写入并校验 |
| `key` | `key` / `code` / `meta` | BACK/HOME/ENTER/DEL/TAB/SPACE/SEARCH/MENU/APP_SWITCH/UP/DOWN/LEFT/RIGHT/PASTE… |
| `launch` | `package/uri/component, waitMs, restart` | 启动应用，默认 `restart` 处理其他屏上的旧后台任务 |
| `wait` | `ms` | 固定等待 |
| `waitText` | `text, exact, timeoutMs` | 轮询无障碍树直到出现文字（不截图） |
| `waitChange` | `timeoutMs, minDiff` | 后台：帧版本+亮度签名；前台：`ScreenCapture` 轮询 |
| `waitIdle` | `quietMs, timeoutMs` | 画面静止 |
| `clip` | `text` | 设置剪贴板（只读用 action=`clip`） |

`observe` / `act` 返回的节点字段：`n`、`ref`、`text`、`desc`、`rid`、`cls`、`b`（边界）、`c`（中心坐标）、`clickable`、`editable`、`focused`、`scrollable`、`checked`、`password` 等。

### 悬浮预览

- 后台模式**执行操作时自动出现**（异步弹出，不阻塞操作）。
- 自绘 View：不依赖 TextView/主题字体，纯 `Canvas` + `Paint` 绘制缩略图和 `✕`。
- 右上角蓝色边框内 `✕` 关闭；**关闭后不再自动弹**，直到显式 `preview enabled:true`。
- 拖动移动（松手自动限制在屏幕内）；单击切换 420px / 240px 大小。
- 抑制状态**按会话记忆**：本会话点 `✕` 后不再自动弹，新开会话自动恢复自动预览；位置、大小持久化到 `/data/local/tmp/pi-vscreen/preview.state`。
- 类型为 `TYPE_APPLICATION_OVERLAY`（仅 shell 权限即可，无需额外 APK / 无障碍服务）。

---

## 设计取舍

- **常驻特权服务**：一次部署，后续全部经 `127.0.0.1:7811` + token 鉴权 HTTP，不再每次起进程；token 经环境变量传递，不出现在进程命令行。
- **直接输入注入**：`InputManager.injectInputEvent` + `displayId`，比 spawn `input` 快且可精确指定屏幕。
- **缓存帧 + JPEG 缓存 + 区域裁剪**：界面静止也能出图，`region` 支持局部放大看清小字；双 Bitmap 复用避免每帧 10MB 分配，20fps 限速兼顾实时预览与 CPU。
- **shell 身份无障碍树**：不要求用户开启系统无障碍服务，不打断其它无障碍服务；节点 ref 带指纹，界面变化自动报 stale。UiAgent 直接输出扁平快照：过滤输入法/无障碍浮层窗口，跳过无意义容器，裁剪屏外/过小节点，设 1500ms 时间预算与访问上限，只回传有意义的文本/按钮/输入框节点；重应用树读取提速约 2–3 倍（QQ 120 节点约 245ms，设置后台首次 248ms / 热路径 28ms）。
- **输入校验**：`SET_TEXT` 后读回验证，失败自动降级剪贴板粘贴（粘贴完成后恢复用户原剪贴板）/ `input text`。
- **不打断用户**：后台启动发现 App 正在主屏可见时返回 `APP_IN_USE_ON_MAIN`；后台任务会自动处理再启动，并校验任务确实落在虚拟屏。
- **trusted display 降级**：部分系统不给 `ADD_TRUSTED_DISPLAY` 时自动去掉 trusted flags 重试。
- **悬浮预览自绘**：不依赖 TextView/主题字体资源，纯 `Canvas` 绘制，支持拖动/缩放/关闭，状态持久化。

## 已知限制

- 悬浮预览是 `TYPE_APPLICATION_OVERLAY`：主屏全屏视频、支付/银行等要求隐藏非系统悬浮窗的页面会把预览临时隐藏（操作不受影响）。
- 同一时间只能有一个 `UiAutomation` 连接，与其它占用该连接的自动化工具可能冲突。
- 锁屏/熄屏运行未支持（需要亮屏解锁）。
- 前台模式会操作真实屏幕，仅显式 `mode:"foreground"` 生效。
- 部分自定义控件（Compose/RN）无障碍 `ACTION_CLICK` 可能返回成功但无效果，已做中心坐标兜底。
- `waitChange` 前台模式通过轮询截图实现，比后台事件驱动稍慢。

---

## 开发

```text
pi-vscreen.ts          # Pi 扩展入口（TypeScript）
pi-vscreen.dex         # 内置控机层（Java → d8 dex）
java/aether/vscreen/   # 守护进程源码（PiVScreen.java / UiAgentMain.java）
docs/images/           # 真机截图
```

重新编译 dex：

```bash
javac -source 8 -target 8 -encoding UTF-8 -cp <android-34.jar> -d out java/aether/vscreen/*.java
java -cp <d8.jar> com.android.tools.r8.D8 --lib <android-34.jar> --min-api 30 --output dex out/aether/vscreen/*.class
cp dex/classes.dex pi-vscreen.dex
```

扩展会按 dex 的 sha256 判断是否需要重新部署；更新 dex 后下一次调用自动推送并重启守护进程。

## License

[MIT](LICENSE)
