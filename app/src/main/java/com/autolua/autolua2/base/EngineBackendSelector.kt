package com.autolua.autolua2.base

import android.content.Context
import android.net.LocalServerSocket
import android.util.Log
import com.autolua.autolua2.extension.AppService
import com.autolua.autolua2.extension.HttpService
import com.autolua.autolua2.extension.OcrService
import com.autolua.autolua2.extension.UserInterface
import com.autolua.autolua2.extension.imp.AppServiceImp
import com.autolua.autolua2.extension.imp.HttpServiceImp
import com.autolua.autolua2.extension.imp.OcrServiceImp
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.view.FloatController
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.engine.base.LuaContext
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineOnLocal
import com.autolua.engine.core.backend.AdbShellEngineConnector
import com.autolua.engine.core.backend.ExecutionMode
import com.autolua.engine.core.backend.ShizukuBridge
import com.autolua.engine.core.root.Client
import com.autolua.engine.extension.accessibility.AccessibilityInputManager
import com.autolua.engine.extension.accessibility.AccessibilityNodeAutomator
import com.autolua.engine.extension.accessibility.AutoLuaAccessibilityService
import com.autolua.engine.extension.display.EmptyDisplay
import com.autolua.engine.extension.display.MediaProjectionDisplay
import com.autolua.engine.extension.display.MediaProjectionHolder
import java.io.File
import java.util.UUID

/**
 * Selects and constructs the AutoLuaEngine instance using the configured execution backend
 * (Root -> ADB Shell UID 2000 -> Shizuku -> Accessibility + MediaProjection).
 */
object EngineBackendSelector {
  private const val TAG = "EngineBackendSelector"
  private const val PREFS_NAME = "autolua2_backend"
  private const val KEY_MODE = "execution_mode"

  @Volatile
  var activeMode: ExecutionMode? = null
    private set

  fun activeModeLabel(): String = activeMode?.displayName ?: "未启动"

  fun getPreferredMode(context: Context): ExecutionMode {
    val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .getString(KEY_MODE, ExecutionMode.AUTO.id)
    return ExecutionMode.fromId(raw)
  }

  fun setPreferredMode(context: Context, mode: ExecutionMode) {
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_MODE, mode.id)
      .apply()
  }

  private fun readLocalProjectFile(relCandidates: List<String>): ByteArray? {
    val rootPath = Configure.localRootDir ?: return null
    val rootFile = File(rootPath)
    val canonicalRoot = runCatching { rootFile.canonicalPath }.getOrNull()?.let {
      if (it.endsWith(File.separatorChar)) it else it + File.separator
    } ?: return null
    for (rel in relCandidates) {
      val clean = rel.replace('\\', '/').trim().removePrefix("/")
      if (clean.isEmpty() || clean.contains("..")) continue
      val f = File(rootFile, clean)
      val canon = runCatching { f.canonicalPath }.getOrNull() ?: continue
      if (canon.startsWith(canonicalRoot) && f.isFile) {
        return runCatching { f.readBytes() }.getOrNull()
      }
    }
    return null
  }

  private fun registerAppServices(builder: AutoLuaEngine.Builder) {
    builder.addLocalService("UI", UserInterfaceImp.instance, UserInterface::class.java)
    builder.addLocalService("FloatController", FloatControllerImp.instance, FloatController::class.java)
    builder.addLocalService("Http", HttpServiceImp.instance, HttpService::class.java)
    builder.addLocalService("Ocr", OcrServiceImp.instance, OcrService::class.java)
    builder.addLocalService("App", AppServiceImp.instance, AppService::class.java)
    // Serve private local project files from the app process when the engine runs under UID 2000
    // (ADB Shell / Shizuku) and cannot directly fopen filesDir/project.
    builder.addCodeProvider(object : AutoLuaEngine.CodeProvider {
      override fun getModule(url: String): AutoLuaEngine.CodeProvider.Code? {
        val mod = url.trim().removePrefix("/").replace('\\', '/').replace('.', '/')
        val bytes = readLocalProjectFile(
          listOf(
            "src/$mod.lua",
            "src/libs/$mod.lua",
            "src/$mod",
            "src/libs/$mod",
            "src/$mod/init.lua",
            "src/libs/$mod/init.lua"
          )
        ) ?: return null
        return AutoLuaEngine.CodeProvider.Code(LuaContext.CodeMode.TEXT_OR_BINARY, bytes)
      }

      override fun getFile(url: String): AutoLuaEngine.CodeProvider.Code? {
        val clean = url.trim().removePrefix("/").replace('\\', '/')
        val bytes = readLocalProjectFile(listOf("src/$clean", "src/libs/$clean", clean)) ?: return null
        return AutoLuaEngine.CodeProvider.Code(LuaContext.CodeMode.TEXT_OR_BINARY, bytes)
      }
    })
    builder.addResourceProvider(object : AutoLuaEngine.ResourceProvider {
      override fun getResource(url: String): ByteArray? {
        val clean = url.trim().removePrefix("/").replace('\\', '/')
        return readLocalProjectFile(listOf("res/$clean"))
      }
    })
  }

  private fun tryRoot(context: Context, cancelOnAdbShell: Boolean = false): AutoLuaEngine? {
    val builder = Client.Builder(context).setCancelOnAdbShell(cancelOnAdbShell)
    registerAppServices(builder)
    return runCatching { builder.build() }.onFailure {
      Log.w(TAG, "Root backend failed: ${it.message}")
    }.getOrNull()?.also {
      activeMode = ExecutionMode.ROOT
      Log.i(TAG, "Started engine with Root backend")
    }
  }

  private fun tryAdbShell(context: Context): AutoLuaEngine? {
    val sock = AdbShellEngineConnector.consumePendingSocket() ?: return null
    val builder = Client.Builder(context).attachAcceptedSocket(sock)
    registerAppServices(builder)
    return runCatching { builder.build() }.onFailure {
      Log.w(TAG, "ADB shell backend handshake failed: ${it.message}")
      runCatching { sock.close() }
    }.getOrNull()?.also {
      activeMode = ExecutionMode.ADB_SHELL
      Log.i(TAG, "Started engine with ADB Shell (UID 2000) backend")
    }
  }

  private fun tryShizuku(context: Context): AutoLuaEngine? {
    if (!ShizukuBridge.hasPermission()) return null
    val socketName = "autolua2_shizuku_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    val serverSocket = runCatching { LocalServerSocket(socketName) }.getOrNull() ?: return null
    val proc = ShizukuBridge.startServerProcess(context.packageCodePath, socketName)
    if (proc == null) {
      runCatching { serverSocket.close() }
      return null
    }
    val acceptedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    val watchdog = Thread({
      try {
        Thread.sleep(5000L)
        if (!acceptedFlag.get()) {
          runCatching { serverSocket.close() }
        }
      } catch (_: InterruptedException) {
        // accepted in time
      }
    }, "AutoLua-ShizukuWatchdog").apply { isDaemon = true; start() }
    return try {
      val accepted = serverSocket.accept()
      acceptedFlag.set(true)
      watchdog.interrupt()
      runCatching { serverSocket.close() }
      val builder = Client.Builder(context).attachAcceptedSocket(accepted)
      registerAppServices(builder)
      builder.build()?.also {
        activeMode = ExecutionMode.SHIZUKU
        Log.i(TAG, "Started engine with Shizuku backend")
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Shizuku backend failed: ${t.message}")
      runCatching { serverSocket.close() }
      runCatching { proc.destroy() }
      null
    }
  }

  private fun tryAccessibility(context: Context): AutoLuaEngine? {
    if (AutoLuaAccessibilityService.activeInstance == null) return null
    val projection = MediaProjectionHolder.get()
    val display = if (projection != null) MediaProjectionDisplay(context, projection) else EmptyDisplay()
    val builder = AutoLuaEngineOnLocal.Builder()
      .setDisplay(display)
      .setInputManager(AccessibilityInputManager())
      .setUiAutomator(AccessibilityNodeAutomator())
      .isRoot(false)
    registerAppServices(builder)
    return runCatching { builder.build() }.onFailure {
      Log.w(TAG, "Accessibility backend failed: ${it.message}")
    }.getOrNull()?.also {
      activeMode = ExecutionMode.ACCESSIBILITY
      Log.i(TAG, "Started engine with Accessibility backend (mediaProjection=${projection != null})")
    }
  }

  fun createEngine(context: Context): AutoLuaEngine {
    val appCtx = context.applicationContext
    val mode = getPreferredMode(appCtx)
    // Always accept incoming ADB shell socket in background for zero-friction UID 2000 activation.
    AdbShellEngineConnector.ensureListening(appCtx)

    val created: AutoLuaEngine? = when (mode) {
      ExecutionMode.ROOT -> tryRoot(appCtx)
      ExecutionMode.ADB_SHELL -> tryAdbShell(appCtx)
      ExecutionMode.SHIZUKU -> tryShizuku(appCtx)
      ExecutionMode.ACCESSIBILITY -> tryAccessibility(appCtx)
      ExecutionMode.AUTO -> {
        tryAdbShell(appCtx)
          ?: tryShizuku(appCtx)
          ?: tryRoot(appCtx, cancelOnAdbShell = true)
          ?: tryAdbShell(appCtx)
          ?: tryAccessibility(appCtx)
      }
    }

    if (created != null) return created
    activeMode = null
    throw IllegalStateException(
      "引擎启动失败（当前模式：${mode.displayName}）。请授予 Root 权限，或在设置中开启无障碍服务 / 通过 ADB Shell 激活。"
    )
  }
}
