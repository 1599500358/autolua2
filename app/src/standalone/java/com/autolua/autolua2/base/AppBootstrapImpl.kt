package com.autolua.autolua2.base

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.autolua.autolua2.BuildConfig
import com.autolua.autolua2.MainService
import com.autolua.autolua2.activity.HomeActivity
import com.autolua.autolua2.activity.SplashActivity
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.project.StandaloneProjectInstaller
import com.autolua.autolua2.project.StandaloneRuntimeConfig
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.autolua2.view.imp.ProjectUiOverlay
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AppBootstrapImpl : AppBootstrap {
  private const val TAG = "StandaloneBootstrap"

  override val isDebugAgent: Boolean = false
  override val mlseDebugEnabled: Boolean = false
  override val serviceStartStickyMode: Int = Service.START_NOT_STICKY
  override val showErrorToastOnScriptError: Boolean = true
  override val promptOverlayOnSplash: Boolean = true
  override val promptNotificationOnSplash: Boolean = true
  override val allowSplashOnDeniedStorage: Boolean = true
  override val displayTitle: String
    get() = StandaloneRuntimeConfig.current().appName
  override val uiEntry: String
    get() = StandaloneRuntimeConfig.current().uiEntry
  override val preloadEntry: String
    get() = StandaloneRuntimeConfig.current().preloadEntry
  override val hasCustomSplash: Boolean
    get() = StandaloneRuntimeConfig.current().hasCustomSplash

  override fun preloadConfig(context: Context) {
    StandaloneRuntimeConfig.get(context)
  }

  override fun loadCustomSplashBitmap(context: Context): Bitmap? {
    val rel = StandaloneRuntimeConfig.get(context).splashAssetPath
    return if (rel.isNotEmpty()) StandaloneRuntimeConfig.decodeAssetBitmap(context, rel) else null
  }

  override fun onAppCreate(app: Application) {
    val cfg = StandaloneRuntimeConfig.get(app)
    AutoLuaEngineProxy.instance.setEntries(cfg.initEntry, cfg.mainEntry)
    // Wait until Root engine is running before popping the floating ball so Android 12+ su dialog isn't obscured.
    AutoLuaEngineProxy.instance.addObserver(AutoLuaEngine.Target.ENGINE.value) { state ->
      if (state == AutoLuaEngine.State.RUNNING && !FloatControllerImp.instance.isShowing()) {
        FloatControllerImp.instance.reShow()
      }
    }
  }

  @SuppressLint("DiscouragedApi")
  override fun configureFloat(fc: FloatControllerImp, context: Context) {
    val cfg = StandaloneRuntimeConfig.get(context)
    val customBmp = if (cfg.floatIconAssetPath.isNotEmpty()) {
      StandaloneRuntimeConfig.decodeAssetBitmap(context, cfg.floatIconAssetPath)
    } else null
    val customIconId = if (customBmp == null && BuildConfig.HAS_CUSTOM_FLOAT_ICON) {
      context.resources.getIdentifier("ic_standalone_float", "drawable", context.packageName)
    } else {
      0
    }
    fc.applyDefaults(
      dockSideName = cfg.floatDockSide,
      yRatioDefault = cfg.floatYRatio,
      autoHideMs = cfg.floatAutoHideMs,
      idleAlphaDefault = cfg.floatIdleAlpha,
      hudEnabledDefault = cfg.floatHudEnabled,
      customIconResId = customIconId,
      customIconBitmap = customBmp
    )
  }

  override fun onSplashReady(activity: Activity, intent: Intent?) {
    val openUiOnly = intent?.getBooleanExtra(SplashActivity.EXTRA_OPEN_UI_ONLY, false) == true
    val appCtx = activity.applicationContext
    CoroutineScope(Dispatchers.Main).launch {
      val projectRootDir = try {
        withContext(Dispatchers.IO) {
          StandaloneProjectInstaller.ensureInstalled(appCtx)
        }
      } catch (e: Exception) {
        Log.e(TAG, "Failed to install standalone project", e)
        UserInterfaceImp.instance.showToast("独立项目解压失败: ${e.message}", 1)
        activity.finish()
        return@launch
      }

      Configure.setLocal(projectRootDir)
      try {
        ContextCompat.startForegroundService(appCtx, Intent(appCtx, MainService::class.java))
      } catch (e: IllegalStateException) {
        Log.w(TAG, "Failed to start MainService", e)
      }

      val cfg = StandaloneRuntimeConfig.get(appCtx)
      AutoLuaEngineProxy.instance.setEntries(cfg.initEntry, cfg.mainEntry)
      AutoLuaEngineProxy.instance.setRootDir(projectRootDir)

      val engineRunning = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.RUNNING
      if (engineRunning) {
        FloatControllerImp.instance.reShow()
      }

      val missingOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(appCtx)
      val mode = cfg.launchMode
      val shouldAutoRun = !openUiOnly && (mode == "runDirectly" || mode == "showUiAndRun")
      val shouldShowHome = openUiOnly || mode == "showUiThenRun" || mode == "showUiAndRun" || missingOverlay

      if (shouldAutoRun) {
        if (!engineRunning) {
          AutoLuaEngineProxy.instance.start()
        }
        if (AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER) == AutoLuaEngine.State.IDLE) {
          if (engineRunning) {
            UserInterfaceImp.instance.showToast("正在启动 ${cfg.appName}...", 0)
          }
          AutoLuaEngineProxy.instance.startTask()
        } else {
          UserInterfaceImp.instance.showToast("${cfg.appName} 正在运行中，点击悬浮控制球可操作", 0)
        }
      }

      if (shouldShowHome) {
        val homeIntent = Intent(activity, HomeActivity::class.java).apply {
          putExtra(HomeActivity.EXTRA_PROJECT_ROOT, projectRootDir)
          if (activity.isFinishing || activity.isDestroyed) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
        }
        activity.startActivity(homeIntent)
      }

      if (!activity.isFinishing) {
        activity.finish()
      }
    }
  }

  private fun openHomeActivity(context: Context, localRoot: String?) {
    val intent = if (!localRoot.isNullOrBlank()) {
      Intent(context, HomeActivity::class.java).apply {
        putExtra(HomeActivity.EXTRA_PROJECT_ROOT, localRoot)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      }
    } else {
      Intent(context, SplashActivity::class.java).apply {
        putExtra(SplashActivity.EXTRA_OPEN_UI_ONLY, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      }
    }
    context.startActivity(intent)
  }

  override fun onFloatOpenConfig(context: Context) {
    if (ProjectUiOverlay.isShowing && !ProjectUiOverlay.isWaiting) {
      ProjectUiOverlay.hide()
      return
    }
    val localRoot = Configure.localRootDir
    if (ProjectUiOverlay.canDrawOverlay(context) &&
      !localRoot.isNullOrBlank() &&
      com.autolua.autolua2.base.ProjectUiHelper.hasUiEntry(localRoot)
    ) {
      val appCtx = context.applicationContext
      ProjectUiOverlay.show(
        context = appCtx,
        rootDir = localRoot,
        requestId = null,
        updateConfigure = false,
        title = displayTitle,
        openHostLabel = "主页",
        onOpenHost = { openHomeActivity(appCtx, localRoot) }
      )
      return
    }
    openHomeActivity(context, localRoot)
  }

  override fun createNotificationContentIntent(context: Context): Intent {
    return Intent(context, SplashActivity::class.java).apply {
      putExtra(SplashActivity.EXTRA_OPEN_UI_ONLY, true)
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
  }

  override fun notificationText(context: Context, stateLabel: String): String {
    return "状态：$stateLabel · 点击打开主页，悬浮控制球可启停脚本"
  }

  override fun shouldShowFloatBeforeEngineReady(): Boolean = false

  override fun resolveProjectUiRoot(context: Context): String {
    return Configure.localRootDir ?: StandaloneProjectInstaller.getProjectDir(context).absolutePath
  }

  override fun onVolumeKeyPressed(keyCode: Int): Boolean {
    if (keyCode != KeyEvent.KEYCODE_VOLUME_DOWN && keyCode != KeyEvent.KEYCODE_VOLUME_UP) return false
    when (StandaloneRuntimeConfig.current().floatVolumeKeyAction) {
      "toggleRun" -> {
        val st = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
        if (st == AutoLuaEngine.State.IDLE) {
          AutoLuaEngineProxy.instance.start()
          AutoLuaEngineProxy.instance.startTask()
        } else {
          AutoLuaEngineProxy.instance.interrupt()
        }
        return true
      }
      "pauseResume" -> {
        val st = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
        if (st == AutoLuaEngine.State.PAUSED) {
          AutoLuaEngineProxy.instance.resume()
        } else if (st == AutoLuaEngine.State.RUNNING) {
          AutoLuaEngineProxy.instance.pause()
        }
        return true
      }
      "toggleFloat" -> {
        if (FloatControllerImp.instance.isShowing()) {
          FloatControllerImp.instance.hide()
        } else {
          FloatControllerImp.instance.show()
        }
        return true
      }
    }
    return false
  }
}
