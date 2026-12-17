# AutoLua2

[简体中文](README.md) | English

[![Platform](https://img.shields.io/badge/Platform-Android%205.1%2B%20(API%2022--34)-3DDC84)](#requirements)
[![Language](https://img.shields.io/badge/Engine-C%2B%2B%20%7C%20Lua%205.4.7%20%7C%20Kotlin-2C2D72)](#key-features)
[![License](https://img.shields.io/badge/License-MIT-blue)](LICENSE)

**AutoLua2** is an open-source Android automation runtime and native engine built around a **develop on PC, run lean on mobile** workflow. For the companion desktop IDE, see **[AutoLua2 Studio](https://github.com/1599500358/autolua2-studio)**.

Instead of embedding a code editor and multi-project manager on the phone, the Android project is split into two focused Gradle flavors:

- **`agent` (Debug Receiver)**: Lightweight companion app (`com.autolua.autolua2`) for connecting to the desktop IDE, executing scripts remotely, off-loop screenshots, live node hierarchy inspection, and Chinese OCR.
- **`standalone` (Single-Project App)**: Packages a single script project into its own installable APK with custom package ID, launcher icon, splash screen, and floating-button styling. Release builds strip Netty, Protobuf, the debug server, and unused OCR into a **single DEX (~4.2 MB)**.

---

## Key Features

### 1. Multi-Backend Execution (Including Rootless Modes)
- Four execution backends with `AUTO` resolution ordered as **`ADB Shell (UID 2000) → Shizuku → Root (su) → Accessibility + MediaProjection`**, plus manual backend override.
- Binds an abstract-namespace Unix Domain Socket (`@autolua2_shell_<pkg>`) immediately during cold start (`MainApp.onCreate`) for zero-friction ADB Shell activation.
- In `AUTO` mode, if an ADB Shell socket arrives while a Root (`su`) prompt is still pending, the pending `su` process is cancelled immediately so the engine switches straight to `ADB Shell`.
- Communicates between the app process and the privileged `Server` over abstract `LocalSocket` UDS. Unexpected disconnects transition cleanly in **`ENGINE → DEBUGGER → WORKER`** order to `IDLE` with exponential-backoff restart, while `force-stop` short-circuits in-flight RPCs with an exit watchdog to prevent orphan processes.

### 2. High-Performance C++ / Lua 5.4.7 Runtime
- **True Pause & Fast Interrupt**: Native `LuaInterpreter` supports genuine pause/resume while chaining user-installed `debug.sethook` callbacks, and interrupts tight loops without `sleep` in tens of milliseconds.
- **Off-Loop Auxiliary Thread (`auxThread_`)**: Screenshots and UI node dumps run off the worker loop **without blocking an active Lua script**. Supports PNG, quality-tuned JPEG, and `maxWidth` scaling via `DisplayCodec`.
- **Protocol v2**: 16 MiB frame limit, fast-fail authentication (`AuthError`), `transient` and `debug_bootstrap` execution isolation (helper probes never overwrite the main script), structured log levels (`d/i/w/e`), on-demand remote `require()` / `loadresource()`, and `DumpNode v2` (full tree or `visibleOnly`).
- **Built-In APIs**:
  - **Vision & Color**: `getColor`, `isColor` (including `!` negated color matching), `whichColor`, `getColorCount`, `isFeature` / `findFeature`, `findImage` / `whichImage`, `saveScreen` (PNG/JPEG), `updateScreen` / `keepScreen`, `autoResetScreen`, `Bitmap`, and `loadImage`.
  - **UI Nodes & Input**: `getRootInActiveWindow`, `UiSelector` / `UiObject` queries, and `tap` / `swipe` / `keyDown` / `keyUp` (supporting `InputManagerGlobal` and native input).
  - **System & Extensions**: `json` (cJSON), `tickCount`, `sleep`, `App` (package info, install checks, storage directory), `Http` (GET/POST), and optional ML Kit Chinese `Ocr` (`recognizeFile` / `recognizeBytes`).
  - **Broad OS Compatibility**: `minSdk 22` through `targetSdk 34`, with a `DisplayManager` `VirtualDisplay` fallback path and reflection-based hidden-API wrappers safe under R8 minification.

### 3. Declarative & Scripted UI
- **Declarative JSON Config UI (`ui.json` / `ui/ui.json`)**: Native Android renderer (`DeclarativeUiRenderer`) supporting multi-page tabs without writing Lua UI code:
  - Supports multi-page tabs (`pages`) and 10 built-in control types: `section`, `divider`, `text`, `switch`, `input`, `number`, `slider`, `select`, `radio`, and `checkbox_group` (plus header descriptions).
  - Two-way binding with `res/config.json` and **named presets** (`res/presets/`) for saving, loading, deleting, and resetting defaults.
- **Scripted UI (`ui/main.lua`)**: Powered by MLN Lite for custom layouts, exposing `UI.getConfig` / `UI.setConfig`, `UI.putSignal`, a global `json` module, and modal confirmation flow via `ProjectActivity`.
- **Self-Healing Config Writes**: `ProjectUiHelper.writeBytesReplacing` (atomic temp-file swap) and `ensureFileWritableByApp` automatically reclaim `res/config.json` files left unwritable (`EACCES`) by external `adb push` while preserving their contents.

### 4. Standalone Packaging & Script Protection
- **Dual Storage Modes**:
  - `standaloneDebug` extracts to `<externalFilesDir>/standalone/<project>/` for ADB hot-push and incremental `res/` sync.
  - `standaloneRelease` extracts to private `filesDir/project/` and rejects external hot-push; under UID 2000 / Shizuku backends, files are streamed securely from the app process over UDS `CodeProvider` / `ResourceProvider`.
- **Script Protection (`AL2E`)**: Optional stripped Lua 5.4.7 bytecode (`luac -s`) combined with **ChaCha20 (`AL2E`)** encryption for `src/*.lua`, decrypted strictly in memory inside `engine.cpp`. Files under `ui/` stay plaintext for the UI runtime.
- **Manifest-Based Upgrades**: Uses a SHA-256 build stamp and `standalone_manifest.txt` to remove stale files on upgrade while preserving `preserveConfigPaths` (default `res/config.json`) and `res/presets/`.
- **Runtime Metadata**: `StandaloneRuntimeConfig` reads `package.json` directly from APK assets at launch, enabling zero-SDK, sub-second template repackaging on the desktop without recompiling `BuildConfig` or `resources.arsc`.

### 5. Floating Control Ball
- Edge-docking floating button with customizable icon, dock side, initial vertical ratio, idle opacity, and auto-hide delay.
- State-aware styling (idle, starting, running, paused, error), optional **HUD status text**, and an **unread error badge**.
- Quick-action menu (start/stop, pause/resume, open config, hide) and an expandable **live log drawer** (`FloatLogDrawer` + `ScriptLogStore`).
- Configurable hardware volume-key shortcuts (`toggleRun` / `pauseResume` / `toggleFloat` / `none`) and persistent notification controls.

---

## Architecture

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

## Repository Layout

```text
autolua2/
├── app/
│   ├── src/main/          # Shared services, UI renderers, floating controller, backend selector, bridges
│   ├── src/agent/         # Debug receiver (AgentActivity, DebugServer/Service)
│   ├── src/standalone/    # Single-project host (HomeActivity, Installer, RuntimeConfig)
│   ├── src/ocr/           # ML Kit Chinese OCR implementation
│   └── src/noocr/         # Lightweight no-OCR stub
├── engine/
│   ├── src/main/cpp/      # Native engine (LuaInterpreter, Display, Json, LuaCrypto, remote, 3rd)
│   └── src/main/java/     # Client/Server IPC, UDS transport, backends, node dumper, display codec
├── build_templates.mjs    # Cross-platform builder for Agent & dual-ABI Release templates
├── build_standalone.bat   # Windows standalone build helper script
└── STANDALONE_BUILD.md    # Detailed standalone build guide (Chinese)
```

---

## Quick Start

### Requirements
- JDK 17 (compatible with Gradle 8.7)
- Android SDK (`compileSdk 34`, `build-tools 34.0.0`)
- Android NDK `25.2.9519653` and CMake
- Node.js 18+ (required for `build_templates.mjs`)

### Clone

```bash
git clone --recursive https://github.com/1599500358/autolua2.git
cd autolua2
```

### Build Commands

```bash
# 1. Build the Agent debug receiver (arm64-v8a + x86_64)
./gradlew :app:assembleAgentDebug -PagentAbis=arm64-v8a,x86_64

# 2. Build a standalone Debug or Release APK
./gradlew :app:assembleStandaloneDebug \
  -PstandaloneProject=/path/to/my_project \
  -PstandaloneAbis=arm64-v8a \
  -PstandaloneIncludeOcr=false

./gradlew :app:assembleStandaloneRelease \
  -PstandaloneProject=/path/to/my_project \
  -PstandaloneAbis=arm64-v8a \
  -PstandaloneIncludeOcr=false

# 3. Build Agent + prebuilt Release templates (outputs to ../autolua2-studio/resources/autolua2)
node build_templates.mjs

# 4. Run engine unit tests
./gradlew :engine:testAgentDebugUnitTest :engine:testStandaloneDebugUnitTest
```

For full packaging flags and signing options, see [STANDALONE_BUILD.md](STANDALONE_BUILD.md).

---

## Example `package.json`

```json
{
  "name": "my_project",
  "version": "1.0.0",
  "description": "Single-project automation script",
  "mainEntry": "src/main.lua",
  "android": {
    "appName": "My Auto App",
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

> Supported `launchMode` values: `showUiThenRun` (default — show config UI first), `runDirectly` (run immediately on launch), and `showUiAndRun` (show UI and start immediately).

---

## Companion Repository

- **[AutoLua2 Studio](https://github.com/1599500358/autolua2-studio)**: Companion desktop IDE featuring device management, Lua 5.4 remote debugging, a color/vision assistant, node inspector, declarative UI preview, and zero-SDK template repackaging.

---

## License

Licensed under the [MIT License](LICENSE).
