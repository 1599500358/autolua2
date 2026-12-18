package com.autolua.autolua2

import android.content.res.Configuration
import com.autolua.autolua2.activity.ProjectActivity
import com.autolua.autolua2.base.AppBootstrapImpl
import com.autolua.autolua2.extension.AppService
import com.autolua.autolua2.extension.HttpService
import com.autolua.autolua2.extension.OcrService
import com.autolua.autolua2.extension.UserInterface
import com.autolua.autolua2.extension.imp.AppServiceImp
import com.autolua.autolua2.extension.imp.HttpServiceImp
import com.autolua.autolua2.extension.imp.OcrServiceImp
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.mln.ActivityLifecycleMonitor
import com.autolua.autolua2.mln.AutoLuaEngineResultCode
import com.autolua.autolua2.mln.AutoLuaEngineState
import com.autolua.autolua2.mln.GlobalStateListener
import com.autolua.autolua2.mln.provider.GlideImageProvider
import com.autolua.autolua2.mln.ud.UI
import com.autolua.autolua2.view.FloatController
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.autolua2.view.imp.ProjectUiOverlay
import com.autolua.autolua2.view.imp.ScriptLogStore
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import com.autolua.engine.core.root.Client
import com.immomo.mls.MLSBuilder
import com.immomo.mls.MLSEngine
import com.immomo.mls.`fun`.lt.SIApplication
import com.immomo.mls.global.LVConfigBuilder
import java.io.File

class MainApp : android.app.Application() {
  @Volatile
  private var hasScriptError: Boolean = false
  @Volatile
  private var lastWorkerState: AutoLuaEngine.State = AutoLuaEngine.State.IDLE

  private fun ensureDir(dir: String) {
    val file = File(dir)
    if (!file.exists()) {
      file.mkdirs()
    }
  }

  override fun onCreate() {
    super.onCreate()
    instance = this
    AppBootstrapImpl.preloadConfig(this)
    com.autolua.engine.core.backend.AdbShellEngineConnector.ensureListening(this)
    val baseDir = (getExternalFilesDir(null) ?: filesDir).absolutePath
    val uiRootDir = (if (baseDir.endsWith("/")) baseDir else "$baseDir/") + "ui/"

    SIApplication.isColdBoot = true
    registerActivityLifecycleCallbacks(ActivityLifecycleMonitor())

    ensureDir(uiRootDir + "cache")
    val config = LVConfigBuilder(this)
      .setRootDir(uiRootDir)
      .setCacheDir(uiRootDir + "cache")
      .setImageDir(uiRootDir + "image")
      .setGlobalResourceDir(uiRootDir + "res")
      .build()

    MLSEngine.init(this, AppBootstrapImpl.mlseDebugEnabled)
      .setLVConfig(config)
      .setImageProvider(GlideImageProvider())
      .setGlobalStateListener(GlobalStateListener())
      .setDefaultLazyLoadImage(false)
      .registerUD()
      .registerSingleInsance(
        MLSBuilder.SIHolder(UI.LUA_CLASS_NAME, UI::class.java)
      )
      .registerConstants(
        AutoLuaEngineState::class.java,
        AutoLuaEngineResultCode::class.java
      )
      .buildWhenReady()

    AppServiceImp.instance.init(this)
    UserInterfaceImp.instance.init(this)
    OcrServiceImp.instance.init(this)
    ScriptLogStore.init(this)
    FloatControllerImp.instance.init(this, 46)
    FloatControllerImp.instance.setDebugMode(AppBootstrapImpl.isDebugAgent)
    AppBootstrapImpl.configureFloat(FloatControllerImp.instance, this)

    AutoLuaEngineProxy.instance.setScriptLogListener { level, source, line, message ->
      ScriptLogStore.append(level, source, line, message)
      if (level >= 3) {
        hasScriptError = true
        FloatControllerImp.instance.setBadge(ScriptLogStore.unreadErrorCount)
        if (AppBootstrapImpl.showErrorToastOnScriptError) {
          val firstLine = message.lineSequence().firstOrNull()?.take(80) ?: "脚本运行异常"
          UserInterfaceImp.instance.showToast("脚本出错: $firstLine", 1)
        }
      }
    }

    FloatControllerImp.instance.setActionListener { action, currentState ->
      when (action) {
        FloatController.Action.START_OR_STOP -> {
          if (currentState == FloatController.State.IDLE || currentState == FloatController.State.ERROR) {
            hasScriptError = false
            if (AppBootstrapImpl.onFloatPrimaryStart(this)) {
              return@setActionListener
            }
            UserInterfaceImp.instance.showToast("正在启动脚本...", 0)
            FloatControllerImp.instance.updateState(FloatController.State.STARTING)
            AutoLuaEngineProxy.instance.start()
            AutoLuaEngineProxy.instance.startTask()
          } else {
            UserInterfaceImp.instance.showToast("正在停止脚本...", 0)
            UserInterfaceImp.instance.cancelAllProjectUiWaits()
            AutoLuaEngineProxy.instance.interrupt()
          }
        }
        FloatController.Action.PAUSE_OR_RESUME -> {
          if (currentState == FloatController.State.PAUSED) {
            AutoLuaEngineProxy.instance.resume()
            UserInterfaceImp.instance.showToast("已恢复脚本", 0)
          } else {
            AutoLuaEngineProxy.instance.pause()
            UserInterfaceImp.instance.showToast("已暂停脚本", 0)
          }
        }
        FloatController.Action.CONFIG -> {
          AppBootstrapImpl.onFloatOpenConfig(this)
        }
        FloatController.Action.LOG -> {
          ScriptLogStore.resetUnreadErrors()
          FloatControllerImp.instance.setBadge(0)
          if (currentState == FloatController.State.ERROR) {
            hasScriptError = false
            FloatControllerImp.instance.updateState(FloatController.State.IDLE)
          }
          FloatControllerImp.instance.toggleLogWindow()
        }
        FloatController.Action.HIDE -> {
          FloatControllerImp.instance.hide()
          UserInterfaceImp.instance.showToast("悬浮球已隐藏，可在通知栏点击「显示悬浮球」恢复", 0)
        }
      }
    }

    AutoLuaEngineProxy.instance.addObserver(AutoLuaEngine.Target.WORKER.value) { workerState ->
      val prev = lastWorkerState
      lastWorkerState = workerState
      when (workerState) {
        AutoLuaEngine.State.IDLE -> {
          FloatControllerImp.instance.hideHud()
          FloatControllerImp.instance.updateState(
            if (hasScriptError) FloatController.State.ERROR else FloatController.State.IDLE
          )
          UserInterfaceImp.instance.clearManualStartFromUi()
          ProjectUiOverlay.closeActiveWait(null, "cancel")
          ProjectActivity.closeActiveWait(null, "cancel")
        }
        AutoLuaEngine.State.STARTING -> {
          hasScriptError = false
          ScriptLogStore.resetUnreadErrors()
          FloatControllerImp.instance.setBadge(0)
          FloatControllerImp.instance.updateState(FloatController.State.STARTING)
        }
        AutoLuaEngine.State.RUNNING, AutoLuaEngine.State.RESUMING -> {
          if (prev == AutoLuaEngine.State.IDLE) {
            hasScriptError = false
            ScriptLogStore.resetUnreadErrors()
            FloatControllerImp.instance.setBadge(0)
          }
          FloatControllerImp.instance.updateState(FloatController.State.RUNNING)
          if (!FloatControllerImp.instance.isShowing()) {
            FloatControllerImp.instance.show()
          }
        }
        AutoLuaEngine.State.PAUSING, AutoLuaEngine.State.PAUSED -> {
          FloatControllerImp.instance.updateState(FloatController.State.PAUSED)
        }
        AutoLuaEngine.State.STOPPING -> {
          FloatControllerImp.instance.updateState(FloatController.State.RUNNING)
        }
      }
    }

    AutoLuaEngineProxy.instance.setErrorListener { err ->
      UserInterfaceImp.instance.showToast(err.message ?: "引擎启动失败", 1)
    }

    AutoLuaEngineProxy.instance.setEngineCreator {
      com.autolua.autolua2.base.EngineBackendSelector.createEngine(this@MainApp)
    }

    AppBootstrapImpl.onAppCreate(this)
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    FloatControllerImp.instance.onConfigurationChanged()
    ProjectUiOverlay.onConfigurationChanged()
  }

  companion object {
    private lateinit var instance: MainApp
    fun getInstance(): MainApp = instance

    fun getPackageNameImpl(): String {
      var sPackageName = instance.packageName
      if (sPackageName.contains(":")) {
        sPackageName = sPackageName.substring(0, sPackageName.lastIndexOf(":"))
      }
      return sPackageName
    }
  }
}
