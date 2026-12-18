package com.autolua.autolua2.base

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.util.Log
import com.autolua.autolua2.MainService
import com.autolua.autolua2.activity.AgentActivity
import com.autolua.autolua2.activity.SplashActivity
import com.autolua.autolua2.debug.DebugServer
import com.autolua.autolua2.debug.DebugServiceImp
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.view.imp.ProjectUiOverlay
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import com.immomo.luanative.hotreload.HotReloadServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object AppBootstrapImpl : AppBootstrap {
  private const val TAG = "AgentBootstrap"
  private const val REMOTE_FETCH_TIMEOUT_MS = 2500

  override val isDebugAgent: Boolean = true
  override val mlseDebugEnabled: Boolean = true
  override val serviceStartStickyMode: Int = Service.START_REDELIVER_INTENT
  override val showErrorToastOnScriptError: Boolean = false
  override val promptOverlayOnSplash: Boolean = false
  override val promptNotificationOnSplash: Boolean = false
  override val allowSplashOnDeniedStorage: Boolean = true
  override val displayTitle: String = "AutoLua2 Agent"
  override val uiEntry: String = "ui/main.lua"
  override val preloadEntry: String = "ui/init.lua"
  override val hasCustomSplash: Boolean = false

  override fun onAppCreate(app: Application) {
    AutoLuaEngineProxy.instance.start()
    try {
      app.startService(Intent(app, MainService::class.java))
    } catch (e: IllegalStateException) {
      Log.w(TAG, "Skipped starting MainService in background", e)
    }
  }

  override fun onSplashReady(activity: Activity, intent: Intent?) {
    val autoStartDebug = intent?.getBooleanExtra(SplashActivity.EXTRA_AUTO_START_DEBUG, false) == true
    val target = Intent(activity, AgentActivity::class.java).apply {
      if (autoStartDebug) {
        putExtra(AgentActivity.EXTRA_AUTO_START_DEBUG, true)
      }
    }
    activity.startActivity(target)
    activity.finish()
  }

  override fun onFloatPrimaryStart(context: Context): Boolean {
    if (!Configure.isRemote) {
      UserInterfaceImp.instance.showToast("请先在 AutoLua2 Studio 中连接并运行一次脚本", 0)
      return true
    }
    if (AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER) != AutoLuaEngine.State.IDLE) {
      UserInterfaceImp.instance.showToast("脚本正在运行中", 0)
      return true
    }
    when (DebugServiceImp.replayLastRemoteScript()) {
      DebugServer.ReplayResult.STARTED ->
        UserInterfaceImp.instance.showToast("正在重新启动上次脚本...", 0)
      DebugServer.ReplayResult.NO_SCRIPT ->
        UserInterfaceImp.instance.showToast("请先在 Studio 中运行一次脚本", 0)
      DebugServer.ReplayResult.KIT_DISCONNECTED ->
        UserInterfaceImp.instance.showToast("调试服务未连接 Studio，请重新连接", 1)
      DebugServer.ReplayResult.WORKER_DISCONNECTED ->
        UserInterfaceImp.instance.showToast("引擎调试通道未就绪，请稍后重试", 0)
    }
    return true
  }

  private fun openAgentActivity(context: Context) {
    val intent = Intent(context, AgentActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    context.startActivity(intent)
  }

  override fun onFloatOpenConfig(context: Context) {
    if (ProjectUiOverlay.isShowing && !ProjectUiOverlay.isWaiting) {
      ProjectUiOverlay.hide()
      return
    }
    val appCtx = context.applicationContext
    if (ProjectUiOverlay.canDrawOverlay(appCtx) && Configure.isRemote) {
      CoroutineScope(Dispatchers.IO).launch {
        val root = resolveProjectUiRoot(appCtx)
        withContext(Dispatchers.Main) {
          if (!root.isNullOrBlank() && ProjectUiHelper.hasUiEntry(root)) {
            ProjectUiOverlay.show(
              context = appCtx,
              rootDir = root,
              requestId = null,
              updateConfigure = false,
              title = "脚本配置",
              openHostLabel = "主页",
              onOpenHost = { openAgentActivity(appCtx) }
            )
          } else {
            openAgentActivity(appCtx)
          }
        }
      }
      return
    }
    openAgentActivity(context)
  }

  override fun createNotificationContentIntent(context: Context): Intent {
    return Intent(context, AgentActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
  }

  override fun notificationText(context: Context, stateLabel: String): String {
    val conn = when {
      DebugServiceImp.isKitConnected -> "Studio 已连接"
      DebugServiceImp.isRunning -> "等待 Studio 连接"
      else -> "调试服务未启动"
    }
    return "$conn · 脚本$stateLabel"
  }

  override fun resolveProjectUiRoot(context: Context): String? {
    val remoteUrl = Configure.remoteBaseUrl
    if (remoteUrl != null) {
      return stageRemoteProjectUi(context, remoteUrl)
    }
    return Configure.localRootDir
  }

  override fun onProjectUiDestroyed() {
    runCatching { HotReloadServer.getInstance().stop() }
  }

  override fun onServiceDestroy(context: Context) {
    runCatching { context.stopService(Intent(context, DebugServiceImp::class.java)) }
  }

  private fun fetchRemoteBytes(urlStr: String): ByteArray? {
    var conn: HttpURLConnection? = null
    return try {
      conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
        connectTimeout = REMOTE_FETCH_TIMEOUT_MS
        readTimeout = REMOTE_FETCH_TIMEOUT_MS
        requestMethod = "GET"
        doInput = true
      }
      if (conn.responseCode == 200) {
        conn.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() }
      } else {
        null
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to fetch remote UI resource: $urlStr (${t.message})")
      null
    } finally {
      conn?.disconnect()
    }
  }

  private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
  }

  private fun stageRemoteProjectUi(context: Context, remoteBaseUrl: String): String? {
    val base = if (remoteBaseUrl.endsWith("/")) remoteBaseUrl else "$remoteBaseUrl/"
    val pkgUiEntry = fetchRemoteBytes("${base}package.json")?.let { bytes ->
      runCatching {
        org.json.JSONObject(String(bytes, Charsets.UTF_8)).optString("uiEntry", "").trim().removePrefix("./")
      }.getOrNull()
    }.orEmpty()
    val preferJson = pkgUiEntry.endsWith(".json", ignoreCase = true)
    val jsonUiBytes: ByteArray?
    val mainBytes: ByteArray?
    if (preferJson) {
      jsonUiBytes = fetchRemoteBytes("$base$pkgUiEntry") ?: fetchRemoteBytes("${base}ui.json") ?: fetchRemoteBytes("${base}ui/ui.json")
      mainBytes = if (jsonUiBytes == null) fetchRemoteBytes("${base}ui/main.lua") else null
    } else {
      mainBytes = fetchRemoteBytes("${base}ui/main.lua")
      jsonUiBytes = if (mainBytes == null) (fetchRemoteBytes("${base}ui.json") ?: fetchRemoteBytes("${base}ui/ui.json")) else null
    }
    if (mainBytes == null && jsonUiBytes == null) return null
    val initBytes = if (mainBytes != null) fetchRemoteBytes("${base}ui/init.lua") else null
    val remoteCfgBytes = fetchRemoteBytes("${base}res/config.json")

    val stageRoot = File(context.getExternalFilesDir(null) ?: context.filesDir, "debug_ui")
    val uiDir = File(stageRoot, "ui").apply { mkdirs() }
    val resDir = File(stageRoot, "res").apply { mkdirs() }
    val mainFile = File(uiDir, "main.lua")
    val jsonFile = File(stageRoot, "ui.json")
    if (mainBytes != null) {
      ProjectUiHelper.writeBytesReplacing(mainFile, mainBytes)
      if (jsonFile.exists()) jsonFile.delete()
    } else if (jsonUiBytes != null) {
      ProjectUiHelper.writeBytesReplacing(jsonFile, jsonUiBytes)
      if (mainFile.exists()) mainFile.delete()
    }
    val initFile = File(uiDir, "init.lua")
    if (initBytes != null) {
      ProjectUiHelper.writeBytesReplacing(initFile, initBytes)
    } else if (initFile.exists()) {
      initFile.delete()
    }
    val localCfg = File(resDir, "config.json")
    if (remoteCfgBytes != null) {
      val seedFile = File(stageRoot, "remote_config_seed.sha256")
      val remoteHash = sha256Hex(remoteCfgBytes)
      val prevSeed = if (seedFile.isFile) seedFile.readText(Charsets.UTF_8).trim() else ""
      if (!localCfg.isFile || prevSeed != remoteHash) {
        ProjectUiHelper.writeBytesReplacing(localCfg, remoteCfgBytes)
        ProjectUiHelper.writeBytesReplacing(seedFile, remoteHash.toByteArray(Charsets.UTF_8))
      }
    }
    ProjectUiHelper.ensureFileWritableByApp(localCfg)
    return stageRoot.absolutePath
  }
}
