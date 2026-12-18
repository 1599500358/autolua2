package com.autolua.autolua2.view.imp

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.autolua.autolua2.R
import com.autolua.autolua2.base.AppBootstrapImpl
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.base.ProjectUiHelper
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.ui.DeclarativeUiRenderer
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import com.immomo.mls.MLSInstance
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Floating-window host for script configuration UIs (`ui.json` via [DeclarativeUiRenderer] or
 * `ui/main.lua` via [MLSInstance]). Replaces the full-screen Activity whenever
 * `SYSTEM_ALERT_WINDOW` is granted so the UI hovers right over the target app/game without
 * switching tasks or hitting Android 10+ background Activity launch restrictions.
 */
@SuppressLint("StaticFieldLeak", "ClickableViewAccessibility")
object ProjectUiOverlay {
  private const val TAG = "ProjectUiOverlay"
  private const val SHOW_SYNC_TIMEOUT_MS = 3000L

  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile
  var isShowing: Boolean = false
    private set

  @Volatile
  var isWaiting: Boolean = false
    private set

  private var appContext: Context? = null
  private var windowManager: WindowManager? = null
  private var rootView: View? = null
  private var layoutParams: WindowManager.LayoutParams? = null
  private var mlnInstance: MLSInstance? = null
  private var jsonUiHandle: DeclarativeUiRenderer.Handle? = null
  private var currentRootDir: String = ""
  private var waitRequestId: String? = null
  private var waitResolved: Boolean = false

  fun canDrawOverlay(context: Context): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context.applicationContext)
  }

  /**
   * Synchronously mounts and displays the floating UI from any thread (intended for background
   * IPC calls such as `UserInterfaceImp.openProjectUi`). Returns `true` if the overlay is visible.
   */
  fun showSync(
    context: Context,
    rootDir: String,
    requestId: String? = null,
    updateConfigure: Boolean = false,
    title: String = AppBootstrapImpl.displayTitle,
    uiEntry: String = AppBootstrapImpl.uiEntry,
    preloadEntry: String = AppBootstrapImpl.preloadEntry,
    openHostLabel: String? = null,
    onOpenHost: (() -> Unit)? = null
  ): Boolean {
    if (!canDrawOverlay(context) || rootDir.isBlank()) return false
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return showInternal(context, rootDir, requestId, updateConfigure, title, uiEntry, preloadEntry, openHostLabel, onOpenHost)
    }
    val latch = CountDownLatch(1)
    val ok = AtomicBoolean(false)
    mainHandler.post {
      try {
        ok.set(showInternal(context, rootDir, requestId, updateConfigure, title, uiEntry, preloadEntry, openHostLabel, onOpenHost))
      } finally {
        latch.countDown()
      }
    }
    latch.await(SHOW_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    return ok.get()
  }

  fun show(
    context: Context,
    rootDir: String,
    requestId: String? = null,
    updateConfigure: Boolean = false,
    title: String = AppBootstrapImpl.displayTitle,
    uiEntry: String = AppBootstrapImpl.uiEntry,
    preloadEntry: String = AppBootstrapImpl.preloadEntry,
    openHostLabel: String? = null,
    onOpenHost: (() -> Unit)? = null
  ) {
    val task = Runnable {
      showInternal(context, rootDir, requestId, updateConfigure, title, uiEntry, preloadEntry, openHostLabel, onOpenHost)
    }
    if (Looper.myLooper() == Looper.getMainLooper()) task.run() else mainHandler.post(task)
  }

  fun closeActiveWait(requestId: String?, result: String = "cancel") {
    val task = Runnable {
      if (!isShowing) return@Runnable
      val curId = waitRequestId ?: return@Runnable
      if (requestId == null || curId == requestId) {
        dismissInternal(result)
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) task.run() else mainHandler.post(task)
  }

  fun hide() {
    val task = Runnable {
      if (isShowing) dismissInternal("cancel")
    }
    if (Looper.myLooper() == Looper.getMainLooper()) task.run() else mainHandler.post(task)
  }

  fun onConfigurationChanged() {
    mainHandler.post {
      val wm = windowManager ?: return@post
      val rv = rootView ?: return@post
      val lp = layoutParams ?: return@post
      if (!isShowing) return@post
      val ctx = appContext ?: return@post
      applyDefaultBounds(ctx, wm, lp)
      runCatching { wm.updateViewLayout(rv, lp) }
    }
  }

  private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).roundToInt()
  private fun dpF(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

  private data class UsableBounds(val width: Int, val height: Int, val insetLeft: Int, val insetTop: Int)

  private fun getUsableBounds(wm: WindowManager): UsableBounds {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val metrics = wm.currentWindowMetrics
      val b = metrics.bounds
      val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
      )
      return UsableBounds(
        width = (b.width() - insets.left - insets.right).coerceAtLeast(320),
        height = (b.height() - insets.top - insets.bottom).coerceAtLeast(320),
        insetLeft = insets.left,
        insetTop = insets.top
      )
    }
    val dm = Resources.getSystem().displayMetrics
    return UsableBounds(dm.widthPixels.coerceAtLeast(320), dm.heightPixels.coerceAtLeast(320), 0, 0)
  }

  private fun applyDefaultBounds(ctx: Context, wm: WindowManager, lp: WindowManager.LayoutParams) {
    val usable = getUsableBounds(wm)
    val landscape = usable.width > usable.height
    val minW = dp(ctx, 260).coerceAtMost((usable.width * 0.94f).toInt())
    val minH = dp(ctx, 240).coerceAtMost((usable.height * 0.90f).toInt())
    val targetW = if (landscape) {
      (usable.width * 0.66f).toInt().coerceAtMost(dp(ctx, 560))
    } else {
      (usable.width * 0.90f).toInt().coerceAtMost(dp(ctx, 480))
    }
    val targetH = if (landscape) {
      (usable.height * 0.88f).toInt()
    } else {
      (usable.height * 0.76f).toInt().coerceAtMost(dp(ctx, 720))
    }
    lp.width = targetW.coerceIn(minW, (usable.width * 0.96f).toInt().coerceAtLeast(minW))
    lp.height = targetH.coerceIn(minH, (usable.height * 0.94f).toInt().coerceAtLeast(minH))
    lp.x = usable.insetLeft + ((usable.width - lp.width) / 2).coerceAtLeast(0)
    lp.y = usable.insetTop + ((usable.height - lp.height) / 2).coerceAtLeast(0)
  }

  private fun showInternal(
    context: Context,
    rootDir: String,
    requestId: String?,
    updateConfigure: Boolean,
    title: String,
    uiEntry: String,
    preloadEntry: String,
    openHostLabel: String?,
    onOpenHost: (() -> Unit)?
  ): Boolean {
    val appCtx = context.applicationContext
    if (!canDrawOverlay(appCtx)) return false
    val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false

    // Dismiss any previously displayed overlay before mounting the new one.
    if (isShowing) {
      dismissInternal("cancel")
    }

    val normalizedRoot = ProjectUiHelper.ensureTrailingSlash(rootDir)
    ProjectUiHelper.ensureFileWritableByApp(File(normalizedRoot, "res/config.json"))
    val jsonUiFile = ProjectUiHelper.resolveJsonUiFile(normalizedRoot, uiEntry)
    val luaUiFile = if (jsonUiFile == null) ProjectUiHelper.resolveUiEntryFile(normalizedRoot, uiEntry) else null
    if (jsonUiFile == null && (luaUiFile == null || !luaUiFile.isFile)) {
      return false
    }

    if (updateConfigure) {
      Configure.setLocal(normalizedRoot)
    }

    val themedCtx = ContextThemeWrapper(appCtx, R.style.Theme_Autolua2)
    val cleanReqId = requestId?.takeIf { it.isNotBlank() }
    val isWaitMode = cleanReqId != null

    val lp = WindowManager.LayoutParams().apply {
      type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
      } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
      }
      format = PixelFormat.RGBA_8888
      gravity = Gravity.START or Gravity.TOP
      flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        (if (isWaitMode) WindowManager.LayoutParams.FLAG_DIM_BEHIND else 0)
      dimAmount = if (isWaitMode) 0.36f else 0f
      softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
        WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
    }
    applyDefaultBounds(themedCtx, wm, lp)

    val cornerRadius = dpF(themedCtx, 16f)
    val root = object : FrameLayout(themedCtx) {
      override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
          val cur = mlnInstance
          if (cur != null) {
            if (event.action != KeyEvent.ACTION_UP) cur.dispatchKeyEvent(event)
            if (!cur.backKeyEnabled) return true
          }
          if (event.action == KeyEvent.ACTION_UP) {
            if (waitRequestId != null) {
              Toast.makeText(appCtx, "已取消运行", Toast.LENGTH_SHORT).show()
            }
            dismissInternal("cancel")
          }
          return true
        }
        return super.dispatchKeyEvent(event)
      }
    }.apply {
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#F50F172A"))
        this.cornerRadius = cornerRadius
        setStroke(dp(themedCtx, 1), Color.parseColor("#3BFFFFFF"))
      }
      outlineProvider = ViewOutlineProvider.BACKGROUND
      clipToOutline = true
      elevation = dpF(themedCtx, 14f)
      isFocusable = true
      isFocusableInTouchMode = true
    }

    val column = LinearLayout(themedCtx).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    }

    // Header bar (draggable)
    val header = LinearLayout(themedCtx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setBackgroundColor(Color.parseColor("#FF1B2434"))
      setPadding(dp(themedCtx, 14), dp(themedCtx, 9), dp(themedCtx, 10), dp(themedCtx, 9))
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
      )
    }

    val dragDot = TextView(themedCtx).apply {
      text = "⋮⋮"
      setTextColor(Color.parseColor("#64748B"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      setPadding(0, 0, dp(themedCtx, 6), 0)
    }
    header.addView(dragDot)

    val titleView = TextView(themedCtx).apply {
      text = title.ifBlank { "脚本配置" }
      setTextColor(Color.parseColor("#F8FAFC"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
      typeface = Typeface.DEFAULT_BOLD
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    header.addView(titleView)

    fun makeChip(label: String, textColorHex: String = "#CBD5E1"): TextView {
      return TextView(themedCtx).apply {
        text = label
        setTextColor(Color.parseColor(textColorHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        setPadding(dp(themedCtx, 8), dp(themedCtx, 4), dp(themedCtx, 8), dp(themedCtx, 4))
        background = GradientDrawable().apply {
          setColor(Color.parseColor("#24FFFFFF"))
          this.cornerRadius = dpF(themedCtx, 6f)
        }
        layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.WRAP_CONTENT,
          ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
          marginStart = dp(themedCtx, 6)
        }
      }
    }

    if (!openHostLabel.isNullOrBlank() && onOpenHost != null) {
      header.addView(makeChip(openHostLabel).apply {
        setOnClickListener {
          dismissInternal("cancel")
          onOpenHost()
        }
      })
    }

    header.addView(makeChip("日志").apply {
      setOnClickListener { FloatControllerImp.instance.showLogWindow() }
    })

    header.addView(makeChip("✕", "#F87171").apply {
      setOnClickListener {
        if (waitRequestId != null) {
          Toast.makeText(appCtx, "已取消运行", Toast.LENGTH_SHORT).show()
        }
        dismissInternal("cancel")
      }
    })

    attachDragMove(header, wm, root, lp)
    column.addView(header)

    // Thin divider below header
    column.addView(View(themedCtx).apply {
      setBackgroundColor(Color.parseColor("#26FFFFFF"))
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(themedCtx, 1))
    })

    // Script UI content container
    val contentContainer = FrameLayout(themedCtx).apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    column.addView(contentContainer)

    // Thin divider above footer
    column.addView(View(themedCtx).apply {
      setBackgroundColor(Color.parseColor("#26FFFFFF"))
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(themedCtx, 1))
    })

    // Footer action bar
    val footer = LinearLayout(themedCtx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setBackgroundColor(Color.parseColor("#FF1B2434"))
      setPadding(dp(themedCtx, 12), dp(themedCtx, 8), dp(themedCtx, 24), dp(themedCtx, 8))
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
      )
    }

    fun makeActionBtn(label: String, bgHex: String, weight: Float, marginEndDp: Int = 0): TextView {
      return TextView(themedCtx).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
          setColor(Color.parseColor(bgHex))
          this.cornerRadius = dpF(themedCtx, 8f)
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(themedCtx, 38), weight).apply {
          this.marginEnd = dp(themedCtx, marginEndDp)
        }
      }
    }

    val workerState = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
    val cancelLabel = if (isWaitMode) "取消" else "关闭"
    val primaryLabel = when {
      isWaitMode -> "确认并继续"
      workerState == AutoLuaEngine.State.IDLE -> "启动脚本"
      workerState == AutoLuaEngine.State.PAUSED -> "继续运行"
      else -> "保存并关闭"
    }

    footer.addView(makeActionBtn(cancelLabel, "#334155", 1f, marginEndDp = 10).apply {
      setOnClickListener {
        if (waitRequestId != null) {
          Toast.makeText(appCtx, "已取消运行", Toast.LENGTH_SHORT).show()
        }
        dismissInternal("cancel")
      }
    })

    footer.addView(makeActionBtn(primaryLabel, "#2563EB", 2f).apply {
      setOnClickListener {
        jsonUiHandle?.flush()
        if (waitRequestId != null) {
          dismissInternal("ok")
          return@setOnClickListener
        }
        val savedRoot = currentRootDir
        dismissInternal("ok")
        val curWorker = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
        if (curWorker == AutoLuaEngine.State.PAUSED) {
          AutoLuaEngineProxy.instance.resume()
          UserInterfaceImp.instance.showToast("已恢复脚本", 0)
          return@setOnClickListener
        }
        if (curWorker != AutoLuaEngine.State.IDLE) {
          UserInterfaceImp.instance.showToast("配置已保存；脚本运行中，停止后将按新配置运行", 0)
          return@setOnClickListener
        }
        if (Configure.isRemote && AppBootstrapImpl.onFloatPrimaryStart(appCtx)) {
          return@setOnClickListener
        }
        if (savedRoot.isNotBlank()) {
          Configure.setLocal(savedRoot)
          AutoLuaEngineProxy.instance.setRootDir(savedRoot)
        }
        if (AppBootstrapImpl.shouldShowFloatBeforeEngineReady() ||
          AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.RUNNING
        ) {
          FloatControllerImp.instance.reShow()
        }
        UserInterfaceImp.instance.markManualStartFromUi()
        UserInterfaceImp.instance.showToast("正在启动脚本，点击悬浮控制球可操作", 0)
        AutoLuaEngineProxy.instance.start()
        AutoLuaEngineProxy.instance.startTask()
      }
    })
    column.addView(footer)
    root.addView(column)

    // Bottom-right resize handle
    val resizeHandle = TextView(themedCtx).apply {
      text = "◢"
      setTextColor(Color.parseColor("#80FFFFFF"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      gravity = Gravity.CENTER
      layoutParams = FrameLayout.LayoutParams(dp(themedCtx, 24), dp(themedCtx, 24), Gravity.END or Gravity.BOTTOM)
    }
    attachDragResize(themedCtx, resizeHandle, wm, root, lp)
    root.addView(resizeHandle)

    // Add outer border stroke overlay so clipped inner child views never hide the border
    root.addView(View(themedCtx).apply {
      background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        this.cornerRadius = cornerRadius
        setStroke(dp(themedCtx, 1), Color.parseColor("#3BFFFFFF"))
      }
      layoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
      isClickable = false
      isFocusable = false
    })

    // Attach window before mounting MLN so layout metrics & view token are available immediately
    try {
      wm.addView(root, lp)
    } catch (t: Throwable) {
      Log.e(TAG, "Failed to add ProjectUiOverlay window", t)
      return false
    }

    appContext = appCtx
    windowManager = wm
    rootView = root
    layoutParams = lp
    currentRootDir = normalizedRoot
    waitRequestId = cleanReqId
    waitResolved = false
    isShowing = true
    isWaiting = isWaitMode

    try {
      if (jsonUiFile != null) {
        jsonUiHandle = DeclarativeUiRenderer.mount(themedCtx, contentContainer, normalizedRoot, jsonUiFile)
      } else {
        val initData = ProjectUiHelper.createInitData(normalizedRoot, uiEntry, preloadEntry).showLoadingView(true)
        val created = MLSInstance(themedCtx, false, false)
        created.setContainer(contentContainer)
        created.setData(initData)
        created.onResume()
        mlnInstance = created
      }
    } catch (t: Throwable) {
      Log.e(TAG, "Failed to mount script UI inside overlay", t)
      dismissInternal("cancel", notifyWait = false)
      return false
    }

    if (cleanReqId != null) {
      UserInterfaceImp.instance.notifyProjectUiShown(cleanReqId)
    }
    return true
  }

  private fun dismissInternal(result: String, notifyWait: Boolean = true) {
    jsonUiHandle?.flush()
    val reqId = waitRequestId
    val shouldResolve = notifyWait && reqId != null && !waitResolved
    waitResolved = true
    waitRequestId = null
    isWaiting = false

    val curMln = mlnInstance
    mlnInstance = null
    val curJson = jsonUiHandle
    jsonUiHandle = null
    val rv = rootView
    rootView = null
    val wm = windowManager
    layoutParams = null
    currentRootDir = ""
    isShowing = false

    if (shouldResolve && reqId != null) {
      UserInterfaceImp.instance.resolveProjectUi(reqId, result)
    }
    if (rv != null && wm != null) {
      runCatching { wm.removeViewImmediate(rv) }
        .onFailure { runCatching { wm.removeView(rv) } }
    }
    runCatching { curJson?.destroy() }
    runCatching {
      curMln?.onPause()
      curMln?.onDestroy()
    }
    AppBootstrapImpl.onProjectUiDestroyed()
  }

  private fun attachDragMove(target: View, wm: WindowManager, rv: View, lp: WindowManager.LayoutParams) {
    var lastX = 0f
    var lastY = 0f
    target.setOnTouchListener { _, ev ->
      when (ev.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          lastX = ev.rawX
          lastY = ev.rawY
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val u = getUsableBounds(wm)
          val maxX = u.insetLeft + (u.width - lp.width).coerceAtLeast(0)
          val maxY = u.insetTop + (u.height - lp.height).coerceAtLeast(0)
          lp.x = (lp.x + (ev.rawX - lastX).toInt()).coerceIn(u.insetLeft, maxX)
          lp.y = (lp.y + (ev.rawY - lastY).toInt()).coerceIn(u.insetTop, maxY)
          lastX = ev.rawX
          lastY = ev.rawY
          if (isShowing) runCatching { wm.updateViewLayout(rv, lp) }
          true
        }
        else -> false
      }
    }
  }

  private fun attachDragResize(
    ctx: Context,
    target: View,
    wm: WindowManager,
    rv: View,
    lp: WindowManager.LayoutParams
  ) {
    var lastX = 0f
    var lastY = 0f
    target.setOnTouchListener { _, ev ->
      when (ev.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          lastX = ev.rawX
          lastY = ev.rawY
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val u = getUsableBounds(wm)
          val minW = dp(ctx, 250).coerceAtMost((u.width * 0.94f).toInt())
          val minH = dp(ctx, 220).coerceAtMost((u.height * 0.90f).toInt())
          val maxW = (u.width * 0.96f).toInt().coerceAtLeast(minW)
          val maxH = (u.height * 0.94f).toInt().coerceAtLeast(minH)
          lp.width = (lp.width + (ev.rawX - lastX).toInt()).coerceIn(minW, maxW)
          lp.height = (lp.height + (ev.rawY - lastY).toInt()).coerceIn(minH, maxH)
          val maxX = u.insetLeft + (u.width - lp.width).coerceAtLeast(0)
          val maxY = u.insetTop + (u.height - lp.height).coerceAtLeast(0)
          lp.x = lp.x.coerceIn(u.insetLeft, maxX)
          lp.y = lp.y.coerceIn(u.insetTop, maxY)
          lastX = ev.rawX
          lastY = ev.rawY
          if (isShowing) runCatching { wm.updateViewLayout(rv, lp) }
          true
        }
        else -> false
      }
    }
  }
}
