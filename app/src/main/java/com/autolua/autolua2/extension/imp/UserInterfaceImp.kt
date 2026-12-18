package com.autolua.autolua2.extension.imp

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.autolua.autolua2.activity.ProjectActivity
import com.autolua.autolua2.base.AppBootstrapImpl
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.base.ProjectUiHelper
import com.autolua.autolua2.extension.FloatView
import com.autolua.autolua2.extension.UserInterface
import com.autolua.autolua2.view.imp.ProjectUiOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class UserInterfaceImp : UserInterface {
  private lateinit var windowManager: WindowManager
  private lateinit var context: Context

  @SuppressLint("StaticFieldLeak")
  companion object {
    private const val TAG = "UserInterfaceImp"
    private const val PROJECT_UI_SIGNAL_PREFIX = "project_ui_result_"
    private const val PROJECT_UI_CONFIG_PREFIX = "project_ui_config_"
    private const val PROJECT_UI_SHOWN_PREFIX = "project_ui_shown_"
    private const val MANUAL_START_SKIP_WINDOW_MS = 5000L
    private const val PROJECT_UI_SHOW_TIMEOUT_MS = 3000L
    val instance: UserInterfaceImp by lazy { UserInterfaceImp() }

    fun projectUiSignalKey(requestId: String): String = "$PROJECT_UI_SIGNAL_PREFIX$requestId"
    fun projectUiConfigKey(requestId: String): String = "$PROJECT_UI_CONFIG_PREFIX$requestId"
    fun projectUiShownKey(requestId: String): String = "$PROJECT_UI_SHOWN_PREFIX$requestId"
  }

  private val requestConfigFiles = ConcurrentHashMap<String, File>()

  @Volatile
  private var lastManualStartFromUiMs: Long = 0L

  fun markManualStartFromUi() {
    lastManualStartFromUiMs = System.currentTimeMillis()
  }

  fun clearManualStartFromUi() {
    lastManualStartFromUiMs = 0L
  }

  fun init(context: Context) {
    this.context = context.applicationContext
    windowManager = this.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  }

  private var currentToast: Toast? = null

  override fun showToast(message: String, duration: Int) {
    CoroutineScope(Dispatchers.Main).launch {
      currentToast?.cancel()
      val t = Toast.makeText(context, message, duration)
      currentToast = t
      t.show()
    }
  }

  override fun hideToast() {
    CoroutineScope(Dispatchers.Main).launch {
      currentToast?.cancel()
      currentToast = null
    }
  }

  override fun createView(uri: String, params: WindowManager.LayoutParams): FloatView? {
    val floatView = FloatViewImp(windowManager, context, params)
    if (!floatView.init(uri)) {
      return null
    }
    return floatView
  }

  private val signals = ConcurrentHashMap<String, LinkedBlockingQueue<Any>>()
  private val lock = ReentrantReadWriteLock()

  private fun getOrPutSignalQueue(signal: String): LinkedBlockingQueue<Any> {
    lock.read {
      signals[signal]?.let { return it }
    }
    val newQueue = LinkedBlockingQueue<Any>()
    lock.write {
      signals[signal]?.let { return it }
      signals[signal] = newQueue
    }
    return newQueue
  }

  override fun putSignal(signal: String, data: Any?) {
    if (data == null) return
    getOrPutSignalQueue(signal).put(data)
  }

  override fun takeSignal(signal: String, timeout: Long): Any? {
    val queue = getOrPutSignalQueue(signal)
    val result = if (timeout >= 0) {
      queue.poll(timeout, TimeUnit.MILLISECONDS)
    } else {
      queue.take()
    }
    if (result != null && isProjectUiSignal(signal)) {
      signals.remove(signal, queue)
    }
    return result
  }

  private fun isProjectUiSignal(signal: String): Boolean {
    return signal.startsWith(PROJECT_UI_SIGNAL_PREFIX) ||
      signal.startsWith(PROJECT_UI_CONFIG_PREFIX) ||
      signal.startsWith(PROJECT_UI_SHOWN_PREFIX)
  }

  fun notifyProjectUiShown(requestId: String) {
    getOrPutSignalQueue(projectUiShownKey(requestId)).offer(true)
  }

  fun resolveProjectUi(requestId: String, result: String) {
    val cfgFile = requestConfigFiles.remove(requestId)
    val cfgKey = projectUiConfigKey(requestId)
    if (result == "ok") {
      val cfgText = try {
        if (cfgFile != null && cfgFile.isFile) cfgFile.readText(Charsets.UTF_8) else null
      } catch (t: Throwable) {
        Log.w(TAG, "Failed to read config file after ProjectActivity ok: ${cfgFile?.absolutePath}", t)
        null
      }
      signals.remove(cfgKey)
      if (!cfgText.isNullOrEmpty()) {
        getOrPutSignalQueue(cfgKey).offer(cfgText)
      }
    } else {
      signals.remove(cfgKey)
    }
    getOrPutSignalQueue(projectUiShownKey(requestId)).offer(result == "ok")
    getOrPutSignalQueue(projectUiSignalKey(requestId)).offer(result)
  }

  fun cancelAllProjectUiWaits() {
    ProjectUiOverlay.closeActiveWait(null, "cancel")
    ProjectActivity.closeActiveWait(null, "cancel")
    requestConfigFiles.clear()
    for ((key, queue) in signals) {
      when {
        key.startsWith(PROJECT_UI_SIGNAL_PREFIX) -> queue.offer("cancel")
        key.startsWith(PROJECT_UI_SHOWN_PREFIX) -> queue.offer(false)
        key.startsWith(PROJECT_UI_CONFIG_PREFIX) -> signals.remove(key, queue)
      }
    }
  }

  override fun openProjectUi(requestId: String): String {
    val now = System.currentTimeMillis()
    if (now - lastManualStartFromUiMs in 0 until MANUAL_START_SKIP_WINDOW_MS) {
      lastManualStartFromUiMs = 0L
      return "skip"
    }
    val rootDir = AppBootstrapImpl.resolveProjectUiRoot(context).orEmpty()
    if (rootDir.isBlank() || !ProjectUiHelper.hasUiEntry(rootDir)) {
      return "no_ui"
    }
    val resKey = projectUiSignalKey(requestId)
    val cfgKey = projectUiConfigKey(requestId)
    val shownKey = projectUiShownKey(requestId)
    signals.remove(resKey)
    signals.remove(cfgKey)
    signals.remove(shownKey)
    val cfgFile = File(rootDir, "res/config.json")
    ProjectUiHelper.ensureFileWritableByApp(cfgFile)
    requestConfigFiles[requestId] = cfgFile

    // Prefer floating overlay window when overlay permission is granted so the UI hovers right
    // over the active app/game without switching tasks or hitting background launch limits.
    if (ProjectUiOverlay.canDrawOverlay(context)) {
      val opened = ProjectUiOverlay.showSync(
        context = context,
        rootDir = rootDir,
        requestId = requestId,
        updateConfigure = false,
        title = if (Configure.isRemote) "脚本配置" else AppBootstrapImpl.displayTitle
      )
      signals.remove(shownKey)
      if (opened) {
        Log.i(TAG, "Opened ProjectUiOverlay for script showUI (requestId=$requestId, remote=${Configure.isRemote})")
        return "opened"
      }
      Log.w(TAG, "ProjectUiOverlay failed to open; falling back to ProjectActivity")
    }
    return try {
      val intent = ProjectUiHelper.buildProjectActivityIntent(
        context,
        rootDir,
        updateConfigure = false
      ).apply {
        putExtra(ProjectActivity.EXTRA_WAIT_REQUEST_ID, requestId)
        addFlags(
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
      }
      context.startActivity(intent)
      val shown = getOrPutSignalQueue(shownKey).poll(
        PROJECT_UI_SHOW_TIMEOUT_MS,
        TimeUnit.MILLISECONDS
      )
      signals.remove(shownKey)
      when (shown) {
        true -> {
          Log.i(TAG, "Opened ProjectActivity for script showUI (requestId=$requestId, remote=${Configure.isRemote})")
          "opened"
        }
        false -> {
          requestConfigFiles.remove(requestId)
          "failed"
        }
        else -> {
          requestConfigFiles.remove(requestId)
          signals.remove(resKey)
          signals.remove(cfgKey)
          Log.w(TAG, "ProjectActivity did not start within ${PROJECT_UI_SHOW_TIMEOUT_MS}ms")
          showToast("无法从后台弹出配置窗口，请授予悬浮窗权限或切回前台后重试", 1)
          "blocked_bg"
        }
      }
    } catch (t: Throwable) {
      requestConfigFiles.remove(requestId)
      signals.remove(shownKey)
      Log.e(TAG, "Failed to open ProjectActivity for script showUI", t)
      "failed"
    }
  }

  override fun closeProjectUi(requestId: String) {
    requestConfigFiles.remove(requestId)
    signals.remove(projectUiConfigKey(requestId))
    signals.remove(projectUiShownKey(requestId))?.offer(false)
    signals.remove(projectUiSignalKey(requestId))?.offer("cancel")
    ProjectUiOverlay.closeActiveWait(requestId, "cancel")
    ProjectActivity.closeActiveWait(requestId, "cancel")
  }

  override fun onRelease() {
    ProjectUiOverlay.closeActiveWait(null, "cancel")
    ProjectActivity.closeActiveWait(null, "cancel")
    requestConfigFiles.clear()
    for ((key, queue) in signals) {
      if (key.startsWith(PROJECT_UI_SHOWN_PREFIX)) {
        queue.offer(false)
      } else {
        queue.offer("cancel")
      }
    }
    signals.clear()
  }
}
