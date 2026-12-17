package com.autolua.autolua2.activity

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import com.autolua.autolua2.R
import com.autolua.autolua2.base.AppBootstrapImpl
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.base.ProjectUiHelper
import com.autolua.autolua2.databinding.ActivityProjectBinding
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.ui.DeclarativeUiRenderer
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import com.immomo.mls.MLSBundleUtils
import com.immomo.mls.MLSInstance
import java.lang.ref.WeakReference

/**
 * Modal MLN UI dialog host used by `UI:openProjectUi(requestId)` in both standalone and agent modes.
 */
class ProjectActivity : AppCompatActivity() {
  private lateinit var binding: ActivityProjectBinding
  private var instance: MLSInstance? = null
  private var jsonUiHandle: DeclarativeUiRenderer.Handle? = null
  private var waitRequestId: String? = null
  private var waitResolved: Boolean = false

  private fun bindWaitRequest(targetIntent: Intent?) {
    val newId = targetIntent?.getStringExtra(EXTRA_WAIT_REQUEST_ID)?.takeIf { it.isNotBlank() }
    if (waitRequestId != null && waitRequestId != newId) {
      resolveWaitResult("cancel")
    }
    waitRequestId = newId
    waitResolved = false
    if (newId != null) {
      activeWaitActivity = WeakReference(this)
      UserInterfaceImp.instance.notifyProjectUiShown(newId)
    } else if (activeWaitActivity?.get() === this) {
      activeWaitActivity = null
    }
  }

  private fun resolveWaitResult(result: String) {
    val id = waitRequestId ?: return
    if (waitResolved) return
    waitResolved = true
    if (activeWaitActivity?.get() === this) {
      activeWaitActivity = null
    }
    UserInterfaceImp.instance.resolveProjectUi(id, result)
  }

  private fun loadMlnUi(targetIntent: Intent?) {
    val frameLayout = binding.root.findViewById<FrameLayout>(R.id.project_ui)
    instance?.onDestroy()
    instance = null
    jsonUiHandle?.destroy()
    jsonUiHandle = null
    frameLayout.removeAllViews()

    val rootDir = targetIntent?.getStringExtra(ProjectUiHelper.EXTRA_LUA_MAIN_DIR) ?: Configure.localRootDir.orEmpty()
    val explicitJson = targetIntent?.getStringExtra(ProjectUiHelper.EXTRA_JSON_UI_PATH)?.let { java.io.File(it) }
    val jsonUiFile = explicitJson?.takeIf { it.isFile } ?: ProjectUiHelper.resolveJsonUiFile(rootDir)
    if (jsonUiFile != null && rootDir.isNotBlank()) {
      jsonUiHandle = DeclarativeUiRenderer.mount(this, frameLayout, rootDir, jsonUiFile)
      return
    }

    val initData = MLSBundleUtils.parseFromBundle(targetIntent?.extras)?.showLoadingView(true)
      ?: return
    val created = MLSInstance(this, false, false)
    created.setContainer(frameLayout)
    created.setData(initData)
    instance = created
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    title = AppBootstrapImpl.displayTitle
    binding = ActivityProjectBinding.inflate(layoutInflater)
    setContentView(binding.root)
    loadMlnUi(intent)
    val mainRootDir = intent.getStringExtra(ProjectUiHelper.EXTRA_LUA_MAIN_DIR)
    bindWaitRequest(intent)

    binding.startProject.text = if (waitRequestId != null) "确认并继续" else getString(R.string.start_project)
    binding.startProject.setOnClickListener {
      jsonUiHandle?.flush()
      if (waitRequestId != null) {
        resolveWaitResult("ok")
        finish()
        return@setOnClickListener
      }
      val dir = mainRootDir ?: Configure.localRootDir
      if (!dir.isNullOrBlank()) {
        Configure.setLocal(dir)
        AutoLuaEngineProxy.instance.setRootDir(dir)
      }
      if (AppBootstrapImpl.shouldShowFloatBeforeEngineReady() ||
        AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.RUNNING
      ) {
        FloatControllerImp.instance.reShow()
      }
      if (AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER) == AutoLuaEngine.State.IDLE) {
        UserInterfaceImp.instance.markManualStartFromUi()
        UserInterfaceImp.instance.showToast("正在启动脚本，点击悬浮控制球可操作", 0)
        AutoLuaEngineProxy.instance.start()
        AutoLuaEngineProxy.instance.startTask()
      } else {
        UserInterfaceImp.instance.showToast("配置已保存；脚本运行中，可通过悬浮控制球停止后按新配置运行", 0)
      }
      finish()
    }

    onBackPressedDispatcher.addCallback(this) {
      if (waitRequestId != null) {
        resolveWaitResult("cancel")
        Toast.makeText(this@ProjectActivity, "已取消运行", Toast.LENGTH_SHORT).show()
      }
      finish()
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    loadMlnUi(intent)
    bindWaitRequest(intent)
    binding.startProject.text = if (waitRequestId != null) "确认并继续" else getString(R.string.start_project)
  }

  override fun onResume() {
    super.onResume()
    instance?.onResume()
  }

  override fun onPause() {
    super.onPause()
    jsonUiHandle?.flush()
    instance?.onPause()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    val cur = instance
    if (cur != null && event.keyCode == KeyEvent.KEYCODE_BACK) {
      if (event.action != KeyEvent.ACTION_UP) cur.dispatchKeyEvent(event)
      if (!cur.backKeyEnabled) return true
    }
    return super.dispatchKeyEvent(event)
  }

  override fun onDestroy() {
    if (!isChangingConfigurations) {
      resolveWaitResult("cancel")
    }
    super.onDestroy()
    jsonUiHandle?.destroy()
    jsonUiHandle = null
    instance?.onDestroy()
    instance = null
    AppBootstrapImpl.onProjectUiDestroyed()
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    if (instance?.onActivityResult(requestCode, resultCode, data) == true) return
    super.onActivityResult(requestCode, resultCode, data)
  }

  companion object {
    const val EXTRA_WAIT_REQUEST_ID = "WAIT_REQUEST_ID"
    @Volatile
    private var activeWaitActivity: WeakReference<ProjectActivity>? = null

    fun closeActiveWait(requestId: String?, result: String = "cancel") {
      val activity = activeWaitActivity?.get() ?: return
      activity.runOnUiThread {
        if (requestId == null || activity.waitRequestId == requestId) {
          activity.resolveWaitResult(result)
          if (!activity.isFinishing && !activity.isDestroyed) {
            activity.finish()
          }
        }
      }
    }
  }
}
