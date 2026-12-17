# 单项目独立打包说明（Standalone Mode）

`autolua2` 内置两个 `mode` 构建变体：

- **`agent`**：轻量级 PC 联调接收器（默认包名 `com.autolua.autolua2`，含调试协议 v2 与中文 OCR），搭配 [AutoLua2 Studio](https://github.com/1599500358/autolua2-studio) 使用。
- **`standalone`**：单项目独立应用（默认包名 `com.autolua.standalone.<项目名>`，支持自定义 `applicationId`，可与 `agent` 共存）。Release 变体自动剥离 Netty、Protobuf 与调试服务；未开启 OCR 时仅约 4.2 MB（单 DEX）。

> **推荐方式**：如无需修改 Android 原生代码，可直接在 [AutoLua2 Studio](https://github.com/1599500358/autolua2-studio) 中使用「模板极速重打包」，无需安装 JDK / Android SDK / Gradle，秒级完成 APK 定制、字节码加密与 v1+v2 签名。

---

## 一、双存储与升级机制

- **`standaloneDebug`**：首次启动解压到应用外置目录 `<externalFilesDir>/standalone/<项目名>/`，支持 ADB 热推代码与 `res/` 增量同步。
- **`standaloneRelease`**：首次启动解压到应用私有目录 `filesDir/project/`，防外部直接读取，并拒绝热推覆盖。在 ADB Shell（UID 2000）或 Shizuku 后端下，应用进程通过 UDS IPC（`CodeProvider` / `ResourceProvider`）按需安全提供脚本与资源。
- **版本升级**：通过 `standalone_build_stamp.txt`（SHA-256）与 `standalone_manifest.txt` 自动更新变更文件并清理已移除的旧文件，同时保留 `preserveConfigPaths`（默认 `res/config.json`）与运行时生成的预设（`res/presets/`）。

---

## 二、使用打包脚本（Windows）

```powershell
# 1. 最简用法（支持项目目录或 .zip 压缩包）
.\build_standalone.bat "C:\path\to\my_project" --offline

# 2. 指定应用名、包名、ABI，并安装启动
.\build_standalone.bat "C:\path\to\my_project" `
  --app-name "MyAutoApp" `
  --app-id "com.example.myautoapp" `
  --abis "arm64-v8a" `
  --offline --install --launch

# 3. 启用内置中文 OCR（默认关闭）
.\build_standalone.bat "C:\path\to\my_project" --abis "arm64-v8a" --include-ocr

# 4. 构建 Release 版本
.\build_standalone.bat "C:\path\to\my_project" --abis "arm64-v8a" --release
```

执行 `.\build_standalone.bat --help` 可查看全部选项。

---

## 三、直接使用 Gradle

```powershell
# 独立版 Debug
.\gradlew.bat :app:assembleStandaloneDebug "-PstandaloneProject=C:\path\to\my_project" "-PstandaloneAbis=arm64-v8a" "-PstandaloneIncludeOcr=false"

# 独立版 Release
.\gradlew.bat :app:assembleStandaloneRelease "-PstandaloneProject=C:\path\to\my_project" "-PstandaloneAbis=arm64-v8a" "-PstandaloneIncludeOcr=false"

# 联调版 Agent Debug
.\gradlew.bat :app:assembleAgentDebug "-PagentAbis=arm64-v8a,x86_64"
```

也可在 `app/standalone.properties`（已加入 `.gitignore`）中保存上述参数；签名密钥请通过 `keystore.properties` 或 `-PsigningStoreFile` / `-PsigningStorePassword` / `-PsigningKeyAlias` / `-PsigningKeyPassword` 传入（切勿提交到仓库）。

### 常用 Gradle 属性

| 属性 | 默认值 | 说明 |
|---|---|---|
| `standaloneProject` | **必填** | 项目目录或 `.zip` 路径（需含 `package.json` 与 `src/main.lua`） |
| `standaloneAppName` | `package.json` 的 `android.appName` 或 `name` | 应用名称 |
| `standaloneAppId` | `com.autolua.standalone.<name>` | Android 包名 |
| `standaloneVersionName` | `package.json` 的 `version` | 版本名 |
| `standaloneVersionCode` | `package.json` 的 `android.versionCode` 或 `1` | 版本号（正整数） |
| `standaloneAbis` | 全部 ABI | 逗号分隔 ABI，如 `arm64-v8a` 或 `x86_64` |
| `standaloneIncludeOcr` | `false` | 是否内置 ML Kit 中文 OCR 模型 |
| `agentAbis` | 全部 ABI | `agent` 变体 ABI 列表 |

---

## 四、批量生成 Agent 与 Release 预置模板

```bash
node build_templates.mjs --offline
```

默认生成 `autolua2-agent.apk`、`agent-meta.json` 以及 `arm64-v8a` / `x86_64`（`noocr`）两个 `standaloneRelease` 模板 APK 与 `manifest.json`，输出至 `../autolua2-studio/resources/autolua2`（可通过 `--out-dir`、`--abis`、`--ocr true,false`、`--skip-agent` 调整）。

---

## 五、产物路径

- **独立版 Debug**：`app/build/outputs/apk/standalone/debug/<项目名>_standalone_<版本>.apk`
- **独立版 Release**：`app/build/outputs/apk/standalone/release/<项目名>_standalone_<版本>.apk`
- **联调版 Agent Debug**：`app/build/outputs/apk/agent/debug/autolua2_agent_<版本>.apk`
