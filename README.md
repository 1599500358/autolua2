# AutoLua2

简体中文 | [English](README.en.md)

[![Platform](https://img.shields.io/badge/Platform-Android%205.1%2B%20(API%2022--34)-3DDC84)](#环境要求)
[![Language](https://img.shields.io/badge/Engine-C%2B%2B%20%7C%20Lua%205.4.7%20%7C%20Kotlin-2C2D72)](#核心特性)
[![License](https://img.shields.io/badge/License-MIT-blue)](LICENSE)

**AutoLua2** 是一个面向 Android 平台的开源 Lua 自动化运行时与原生引擎，采用 **「PC 端开发调试 + 手机端精简运行」** 架构。配套桌面 IDE 见 **[AutoLua2 Studio](https://github.com/1599500358/autolua2-studio)**。

移动端不再内置脚本编辑器与多项目管理界面，而是拆分为两个职责清晰的构建形态：

- **`agent`（联调接收器）**：轻量调试端（`com.autolua.autolua2`），负责连接 PC IDE、热执行脚本、离环截图、实时抓节点树与中文 OCR。
- **`standalone`（单项目独立 App）**：一个脚本项目即一个独立 APK，可自定义包名、图标、启动图与悬浮球样式；Release 版自动剥离 Netty、Protobuf、调试服务与未启用的 OCR，**单 DEX 约 4.2 MB**。

---

## 核心特性

### 1. 多后端特权与免 Root 引擎
- 支持 4 种执行后端，默认 `AUTO` 模式按 **`ADB Shell (UID 2000) → Shizuku → Root (su) → 无障碍 + MediaProjection`** 顺序自动选择，也可手动固定后端。
- 应用冷启动（`MainApp.onCreate`）即监听抽象命名空间 Unix Domain Socket（`@autolua2_shell_<pkg>`），实现零阻力 ADB Shell 激活。
- 在 `AUTO` 模式下，若 Root 授权弹窗尚在等待且收到 ADB Shell 连接，引擎会立即中止挂起的 `su` 进程并毫秒级切入 `ADB Shell`。
- App 进程与特权 `Server` 通过抽象 `LocalSocket` UDS 通信；异常断开时严格按 **`ENGINE → DEBUGGER → WORKER`** 顺序置 `IDLE` 并执行指数退避自动重启；`force-stop` 时主动短接未完成 RPC 并通过退出看门狗保证无孤儿进程残留。

### 2. 高性能 C++ / Lua 5.4.7 运行时
- **真正可暂停与快速中断**：原生 `LuaInterpreter` 支持脚本暂停/恢复（并安全链式保留用户自定义的 `debug.sethook`），可在数十毫秒内打断不含 `sleep` 的纯死循环。
- **离环辅助线程（Off-loop `auxThread_`）**：截图与节点树抓取在独立线程完成，**不阻塞正在运行中的 Lua Worker**；支持 PNG、JPEG（可调质量）与 `maxWidth` 硬件位图缩放（`DisplayCodec`）。
- **调试协议 v2**：16 MiB 帧上限、快速鉴权失败（`AuthError`）、`transient` / `debug_bootstrap` 执行隔离（辅助探测不会覆盖主脚本状态）、结构化日志级别（`d/i/w/e`）、按需远程 `require()` / `loadresource()` 与 `DumpNode v2`（支持全量与 `visibleOnly`）。
- **丰富的内置 API**：
  - **图色与视觉**：`getColor`、`isColor`（含 `!` 取反色）、`whichColor`、`getColorCount`、`isFeature` / `findFeature`、`findImage` / `whichImage`、`saveScreen`（PNG/JPEG）、`updateScreen` / `keepScreen`、`autoResetScreen`、`Bitmap` 与 `loadImage`。
  - **控件与输入**：`getRootInActiveWindow`、`UiSelector` / `UiObject` 节点查询、`tap` / `swipe` / `keyDown` / `keyUp`（支持 `InputManagerGlobal` 与原生输入）。
  - **系统与扩展**：`json`（cJSON）、`tickCount`、`sleep`、`App`（包信息/安装检测/存储目录）、`Http`（GET/POST）、可选 ML Kit 中文 `Ocr`（`recognizeFile` / `recognizeBytes`）。
  - **高版本兼容**：支持 `minSdk 22` 至 `targetSdk 34`，内置 `DisplayManager` `VirtualDisplay` 回退路径与反射隐藏 API 封装（兼容 R8 混淆）。

### 3. 声明式与脚本式双 UI 体系
- **声明式 JSON 配置 UI（`ui.json` / `ui/ui.json`）**：原生 Android 渲染器（`DeclarativeUiRenderer`），无需编写 Lua UI 代码即可构建多页签配置页：
  - 支持多页签（`pages`）与 10 类组件：`section`、`divider`、`text`、`switch`、`input`、`number`、`slider`、`select`、`radio`、`checkbox_group`（含顶部说明文本）。
  - 与 `res/config.json` 自动双向绑定，内置**命名预设**（`res/presets/`）：支持另存、下拉切换、删除与一键重置默认。
- **脚本式 UI（`ui/main.lua`）**：基于 MLN Lite，支持自定义复杂布局、`UI.getConfig` / `UI.setConfig`、`UI.putSignal` 与全局 `json` 模块，支持在运行时通过 `ProjectActivity` 弹窗阻塞等待用户确认。
- **配置写入自愈**：内置 `ProjectUiHelper.writeBytesReplacing`（临时文件原子替换）与 `ensureFileWritableByApp`，在打开 UI 前自动回收因外部 `adb push` 导致的不可写（`EACCES`）`res/config.json` 并保留原有配置。

### 4. 单项目独立打包与脚本保护
- **双模式存储**：
  - `standaloneDebug` 解压至 `<externalFilesDir>/standalone/<项目名>/`，支持 ADB 热推与 `res/` 增量同步。
  - `standaloneRelease` 解压至私有目录 `filesDir/project/`，拒绝外部热推；在 UID 2000 / Shizuku 后端下通过 UDS `CodeProvider` / `ResourceProvider` 安全回传给引擎。
- **脚本保护（`AL2E`）**：支持将 `src/*.lua` 编译为去符号 Lua 5.4.7 字节码（`luac -s`）并以 **ChaCha20（`AL2E` 封装）** 加密，执行时由 `engine.cpp` 仅在内存中解密加载；`ui/` 目录保持明文以兼容界面运行时。
- **清单增量升级**：基于 SHA-256 摘要与 `standalone_manifest.txt` 自动清理已删除的旧资源，同时保留 `preserveConfigPaths`（默认 `res/config.json`）与 `res/presets/`。
- **运行时元数据驱动**：`StandaloneRuntimeConfig` 直接读取打包内的 `package.json`，无需重新编译 `BuildConfig` 或 `resources.arsc`，使 PC 端可以直接对预置模板 APK 进行零 SDK 秒级重打包。

### 5. 现代悬浮控制球
- 贴边吸附悬浮球，支持自定义图标、停靠侧、初始纵向位置、空闲透明度与自动隐藏延时。
- 按引擎状态实时切换视觉状态（空闲 / 启动中 / 运行中 / 暂停 / 错误），支持状态栏 **HUD 文本** 与**未读错误角标**。
- 内置快捷操作面板（启动/停止、暂停/恢复、打开配置、隐藏）与**可展开实时日志抽屉**（`FloatLogDrawer` + `ScriptLogStore`）。
- 支持配置音量键快捷动作（`toggleRun` / `pauseResume` / `toggleFloat` / `none`）及常驻通知栏控制。

---

## 架构概览

```text
+-----------------------------------+        TCP :8176 (Protocol v2)        +------------------------------------+
|          AutoLua2 Studio          | <===================================> |        AutoLua2 Agent APK          |
|  Editor / Debugger / Color / UI   |   Auth, Execute, Log, Screenshot,     |  DebugServer (Netty + Protobuf)    |
+-----------------------------------+   DumpNode, GetCode/GetResource       |  ProjectActivity (UI / ML Kit OCR) |
                                                                            +-----------------+------------------+
                                                                                              |
                                                                              Abstract UDS (@autolua2_shell_* /
                                                                              @autolua2_ipc_*) + Parcel RPC
                                                                                              |
                                                                            +-----------------v------------------+
                                                                            |     Privileged Engine Server       |
                                                                            |  ADB Shell / Shizuku / Root / A11y |
                                                                            |  libengine.so (C++ + Lua 5.4.7)    |
                                                                            |  - Worker loop & AL2E ChaCha20     |
                                                                            |  - Off-loop auxThread_ (Capture)   |
                                                                            +------------------------------------+
```

---

## 项目结构

```text
autolua2/
├── app/
│   ├── src/main/          # 公共服务、UI 渲染器、悬浮球、后端选择器、扩展桥接
│   ├── src/agent/         # 联调接收器 (AgentActivity, DebugServer/Service)
│   ├── src/standalone/    # 单项目宿主 (HomeActivity, Installer, RuntimeConfig)
│   ├── src/ocr/           # ML Kit 中文 OCR 实现
│   └── src/noocr/         # 精简无 OCR 空实现
├── engine/
│   ├── src/main/cpp/      # 原生引擎 (LuaInterpreter, Display, Json, LuaCrypto, 远程协议, 3rd)
│   └── src/main/java/     # Client/Server IPC, UDS 传输, 后端桥接, 节点转储, 显示编解码
├── build_templates.mjs    # 跨平台批量构建 Agent 与双 ABI Release 模板
├── build_standalone.bat   # Windows 单项目独立打包脚本
└── STANDALONE_BUILD.md    # 独立打包详细说明
```

---

## 快速开始

### 环境要求
- JDK 17（兼容 Gradle 8.7）
- Android SDK（`compileSdk 34`、`build-tools 34.0.0`）
- Android NDK `25.2.9519653` 与 CMake
- Node.js 18+（运行 `build_templates.mjs` 时需要）

### 拉取代码

```bash
git clone --recursive https://github.com/1599500358/autolua2.git
cd autolua2
```

### 常用构建命令

```bash
# 1. 构建联调版 Agent（arm64-v8a + x86_64）
./gradlew :app:assembleAgentDebug -PagentAbis=arm64-v8a,x86_64

# 2. 构建单项目独立版 Debug / Release
./gradlew :app:assembleStandaloneDebug \
  -PstandaloneProject=/path/to/my_project \
  -PstandaloneAbis=arm64-v8a \
  -PstandaloneIncludeOcr=false

./gradlew :app:assembleStandaloneRelease \
  -PstandaloneProject=/path/to/my_project \
  -PstandaloneAbis=arm64-v8a \
  -PstandaloneIncludeOcr=false

# 3. 一键生成 Agent 与 Studio 预置 Release 模板（输出至 ../autolua2-studio/resources/autolua2）
node build_templates.mjs

# 4. 运行引擎单元测试
./gradlew :engine:testAgentDebugUnitTest :engine:testStandaloneDebugUnitTest
```

更多独立打包参数与签名说明请查看 [STANDALONE_BUILD.md](STANDALONE_BUILD.md)。

---

## 脚本项目 `package.json` 示例

```json
{
  "name": "my_project",
  "version": "1.0.0",
  "description": "单项目自动化脚本",
  "mainEntry": "src/main.lua",
  "android": {
    "appName": "我的脚本",
    "applicationId": "com.example.myproject",
    "versionCode": 1,
    "launchMode": "showUiThenRun",
    "icon": "res/brand/icon.png",
    "splash": "res/brand/splash.png",
    "preserveConfigPaths": ["res/config.json"]
  },
  "float": {
    "icon": "res/brand/float.png",
    "dockSide": "right",
    "yRatio": 0.4,
    "idleAlpha": 0.55,
    "volumeKeyAction": "none"
  },
  "build": {
    "bytecode": true,
    "encrypt": true
  }
}
```

> `launchMode` 支持 `showUiThenRun`（默认，先展示配置页）、`runDirectly`（启动即运行）与 `showUiAndRun`（同时展示并运行）。

---

## 配套项目

- **[AutoLua2 Studio](https://github.com/1599500358/autolua2-studio)**：配套 PC 桌面 IDE，集成设备管理、Lua 5.4 远程调试、图色助手、控件检查器、声明式 UI 预览与零 SDK 模板重打包。

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
