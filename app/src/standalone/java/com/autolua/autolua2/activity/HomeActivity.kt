package com.autolua.autolua2.activity

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.autolua.autolua2.BuildConfig
import com.autolua.autolua2.MainService
import com.autolua.autolua2.base.AppBootstrapImpl
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.base.ProjectUiHelper
import com.autolua.autolua2.databinding.ActivityHomeBinding
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.project.StandaloneConfig
import com.autolua.autolua2.project.StandaloneProjectInstaller
import com.autolua.autolua2.project.StandaloneRuntimeConfig
import com.autolua.autolua2.ui.DeclarativeUiRenderer
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.engine.common.Observer
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import com.immomo.mls.MLSInstance

/**
 * Single-project standalone host activity: header + permission banner + embedded MLN config UI + action bar.
 */
class HomeActivity : AppCompatActivity() {
  private lateinit var binding: ActivityHomeBinding
  private var mlnInstance: MLSInstance? = null
  private var jsonUiHandle: DeclarativeUiRenderer.Handle? = null
  private var projectRootDir: String = ""
  private var lastBackTime = 0L
  private lateinit var runtimeConfig: StandaloneConfig

  private val engineObserver = object : Observer<AutoLuaEngine.State> {
    override fun onUpdate(data: AutoLuaEngine.State, flags: Int) {
      if (flags == AutoLuaEngine.Target.WORKER.value || flags == AutoLuaEngine.Target.ENGINE.value) {
        runOnUiThread { renderState() }
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    supportActionBar?.hide()
    binding = ActivityHomeBinding.inflate(layoutInflater)
    setContentView(binding.root)

    runtimeConfig = StandaloneRuntimeConfig.get(this)
    binding.homeTitle.text = runtimeConfig.appName
    binding.emptyTitle.text = runtimeConfig.appName
    binding.emptyDesc.text = runtimeConfig.description.ifBlank {
      "v${runtimeConfig.projectVersion} · 单项目独立脚本"
    }

    projectRootDir = intent.getStringExtra(EXTRA_PROJECT_ROOT)
      ?.takeIf { it.isNotBlank() }
      ?: Configure.localRootDir
      ?: StandaloneProjectInstaller.getProjectDir(this).absolutePath

    Configure.setLocal(projectRootDir)
    AutoLuaEngineProxy.instance.setEntries(
      runtimeConfig.initEntry,
      runtimeConfig.mainEntry
    )
    AutoLuaEngineProxy.instance.setRootDir(projectRootDir)

    mountConfigUi()
    bindActions()
    renderPermissions()
    renderState()

    AutoLuaEngineProxy.instance.addObserver(engineObserver)

    onBackPressedDispatcher.addCallback(this) {
      val workerIdle = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER) == AutoLuaEngine.State.IDLE
      if (workerIdle && isTaskRoot) {
        val now = System.currentTimeMillis()
        if (now - lastBackTime < 3000L) {
          FloatControllerImp.instance.hideAll()
          stopService(Intent(this@HomeActivity, MainService::class.java))
          finish()
        } else {
          lastBackTime = now
          Toast.makeText(this@HomeActivity, "再按一次退出应用", Toast.LENGTH_SHORT).show()
        }
      } else {
        moveTaskToBack(true)
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    val newRoot = intent.getStringExtra(EXTRA_PROJECT_ROOT)?.takeIf { it.isNotBlank() }
    if (newRoot != null && newRoot != projectRootDir) {
      projectRootDir = newRoot
      Configure.setLocal(projectRootDir)
      AutoLuaEngineProxy.instance.setRootDir(projectRootDir)
      mountConfigUi()
    }
    renderPermissions()
    renderState()
  }

  private fun mountConfigUi() {
    mlnInstance?.onDestroy()
    mlnInstance = null
    jsonUiHandle?.destroy()
    jsonUiHandle = null
    binding.homeUiContainer.removeAllViews()
    if (projectRootDir.isNotBlank()) {
      ProjectUiHelper.ensureFileWritableByApp(java.io.File(projectRootDir, "res/config.json"))
    }

    val jsonUiFile = ProjectUiHelper.resolveJsonUiFile(projectRootDir, runtimeConfig.uiEntry)
    if (jsonUiFile != null) {
      binding.homeEmptyState.visibility = View.GONE
      binding.homeUiContainer.visibility = View.VISIBLE
      try {
        jsonUiHandle = DeclarativeUiRenderer.mount(this, binding.homeUiContainer, projectRootDir, jsonUiFile)
      } catch (t: Throwable) {
        Log.e(TAG, "Failed to load declarative ui.json", t)
        binding.homeUiContainer.visibility = View.GONE
        binding.homeEmptyState.visibility = View.VISIBLE
        binding.emptyHint.text = "声明式配置界面加载失败：${t.message}"
      }
      return
    }

    if (ProjectUiHelper.hasUiEntry(projectRootDir, runtimeConfig.uiEntry)) {
      binding.homeEmptyState.visibility = View.GONE
      binding.homeUiContainer.visibility = View.VISIBLE
      try {
        val initData = ProjectUiHelper.createInitData(projectRootDir).showLoadingView(true)
        val created = MLSInstance(this, false, false)
        created.setContainer(binding.homeUiContainer)
        created.setData(initData)
        mlnInstance = created
      } catch (t: Throwable) {
        Log.e(TAG, "Failed to load MLN config UI", t)
        binding.homeUiContainer.visibility = View.GONE
        binding.homeEmptyState.visibility = View.VISIBLE
        binding.emptyHint.text = "配置界面加载失败：${t.message}"
      }
    } else {
      binding.homeUiContainer.visibility = View.GONE
      binding.homeEmptyState.visibility = View.VISIBLE
    }
  }

  private fun bindActions() {
    binding.btnLogs.setOnClickListener {
      FloatControllerImp.instance.showLogWindow()
    }
    binding.btnAbout.setOnClickListener {
      showAboutDialog()
    }
    binding.btnPrimary.setOnClickListener {
      val worker = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
      when (worker) {
        AutoLuaEngine.State.IDLE -> {
          jsonUiHandle?.flush()
          Configure.setLocal(projectRootDir)
          AutoLuaEngineProxy.instance.setRootDir(projectRootDir)
          if (AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.RUNNING) {
            FloatControllerImp.instance.reShow()
          }
          UserInterfaceImp.instance.markManualStartFromUi()
          UserInterfaceImp.instance.showToast("正在启动脚本，点击悬浮控制球可操作", 0)
          AutoLuaEngineProxy.instance.start()
          AutoLuaEngineProxy.instance.startTask()
        }
        AutoLuaEngine.State.PAUSED -> {
          AutoLuaEngineProxy.instance.resume()
          UserInterfaceImp.instance.showToast("已恢复脚本", 0)
        }
        else -> {
          UserInterfaceImp.instance.cancelAllProjectUiWaits()
          AutoLuaEngineProxy.instance.interrupt()
          UserInterfaceImp.instance.showToast("正在停止脚本...", 0)
        }
      }
    }
    binding.btnSecondary.setOnClickListener {
      val worker = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
      when (worker) {
        AutoLuaEngine.State.RUNNING, AutoLuaEngine.State.RESUMING -> {
          AutoLuaEngineProxy.instance.pause()
          UserInterfaceImp.instance.showToast("已暂停脚本", 0)
        }
        AutoLuaEngine.State.PAUSED, AutoLuaEngine.State.PAUSING -> {
          UserInterfaceImp.instance.cancelAllProjectUiWaits()
          AutoLuaEngineProxy.instance.interrupt()
          UserInterfaceImp.instance.showToast("正在停止脚本...", 0)
        }
        else -> {
          if (hasOverlayPermission()) {
            FloatControllerImp.instance.show()
            UserInterfaceImp.instance.showToast("已显示悬浮控制球", 0)
          } else {
            openOverlaySettings()
          }
        }
      }
    }
  }

  private fun hasOverlayPermission(): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
  }

  private fun hasNotificationPermission(): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
      ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
  }

  private fun openOverlaySettings() {
    try {
      startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    } catch (e: Exception) {
      Log.w(TAG, "Failed to open overlay settings", e)
    }
  }

  private fun renderPermissions() {
    val missingOverlay = !hasOverlayPermission()
    val missingNotif = !hasNotificationPermission()
    if (!missingOverlay && !missingNotif) {
      binding.permBanner.visibility = View.GONE
      return
    }
    binding.permBanner.visibility = View.VISIBLE
    if (missingOverlay) {
      binding.permBannerText.text = "缺少「悬浮窗权限」，悬浮控制球与后台弹窗将不可用"
      binding.btnGrantPerm.setOnClickListener { openOverlaySettings() }
    } else {
      binding.permBannerText.text = "缺少「通知权限」，无法从通知栏快速恢复悬浮球"
      binding.btnGrantPerm.setOnClickListener {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 201)
        }
      }
    }
  }

  private fun renderState() {
    val worker = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
    val stateText = when (worker) {
      AutoLuaEngine.State.IDLE -> "空闲"
      AutoLuaEngine.State.STARTING -> "启动中"
      AutoLuaEngine.State.RUNNING -> "运行中"
      AutoLuaEngine.State.STOPPING -> "停止中"
      AutoLuaEngine.State.PAUSING -> "暂停中"
      AutoLuaEngine.State.PAUSED -> "已暂停"
      AutoLuaEngine.State.RESUMING -> "恢复中"
    }
    binding.homeSubtitle.text = "v${runtimeConfig.projectVersion} · $stateText"

    when (worker) {
      AutoLuaEngine.State.IDLE -> {
        binding.btnPrimary.text = "启动脚本"
        binding.btnPrimary.setBackgroundColor(Color.parseColor("#2563EB"))
        binding.btnSecondary.text = "悬浮球"
      }
      AutoLuaEngine.State.PAUSED, AutoLuaEngine.State.PAUSING -> {
        binding.btnPrimary.text = "继续运行"
        binding.btnPrimary.setBackgroundColor(Color.parseColor("#D97706"))
        binding.btnSecondary.text = "停止"
      }
      else -> {
        binding.btnPrimary.text = "停止脚本"
        binding.btnPrimary.setBackgroundColor(Color.parseColor("#DC2626"))
        binding.btnSecondary.text = "暂停"
      }
    }
  }

  private fun showAboutDialog() {
    val storageDesc = if (StandaloneProjectInstaller.isPrivateStorage) "私有内部存储" else "调试外置存储（支持 ADB 热推）"
    val ocrDesc = if (BuildConfig.ENABLE_OCR) "已内置中文 OCR" else "未包含 OCR（精简版）"
    val protectDesc = when {
      runtimeConfig.bytecode && runtimeConfig.encrypt -> "字节码 + 内存加密 (AL2E)"
      runtimeConfig.encrypt -> "内存加密 (AL2E)"
      runtimeConfig.bytecode -> "去符号字节码 (luac -s)"
      else -> "明文"
    }
    val msg = buildString {
      if (runtimeConfig.description.isNotBlank()) {
        appendLine(runtimeConfig.description)
        appendLine()
      }
      appendLine("版本：${runtimeConfig.projectVersion} (${runtimeConfig.versionCode})")
      appendLine("包名：$packageName")
      appendLine("存储模式：$storageDesc")
      appendLine("脚本保护：$protectDesc")
      appendLine("OCR 引擎：$ocrDesc")
      appendLine("启动模式：${runtimeConfig.launchMode}")
      appendLine("入口：${runtimeConfig.mainEntry}")
    }.trim()

    AlertDialog.Builder(this)
      .setTitle(runtimeConfig.appName)
      .setMessage(msg)
      .setPositiveButton("确定", null)
      .setNeutralButton("重置悬浮球位置") { _, _ ->
        FloatControllerImp.instance.resetPosition()
        Toast.makeText(this, "悬浮球位置已重置", Toast.LENGTH_SHORT).show()
      }
      .show()
  }

  override fun onResume() {
    super.onResume()
    mlnInstance?.onResume()
    renderPermissions()
    renderState()
  }

  override fun onPause() {
    super.onPause()
    jsonUiHandle?.flush()
    mlnInstance?.onPause()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.action == KeyEvent.ACTION_DOWN && AppBootstrapImpl.onVolumeKeyPressed(event.keyCode)) {
      return true
    }
    val cur = mlnInstance
    if (cur != null && event.keyCode == KeyEvent.KEYCODE_BACK) {
      if (event.action != KeyEvent.ACTION_UP) cur.dispatchKeyEvent(event)
      if (!cur.backKeyEnabled) return true
    }
    return super.dispatchKeyEvent(event)
  }

  override fun onDestroy() {
    AutoLuaEngineProxy.instance.removeObserver(engineObserver)
    jsonUiHandle?.destroy()
    jsonUiHandle = null
    mlnInstance?.onDestroy()
    mlnInstance = null
    super.onDestroy()
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    if (mlnInstance?.onActivityResult(requestCode, resultCode, data) == true) return
    super.onActivityResult(requestCode, resultCode, data)
  }

  companion object {
    private const val TAG = "HomeActivity"
    const val EXTRA_PROJECT_ROOT = "PROJECT_ROOT"
  }
}
