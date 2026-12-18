package com.autolua.autolua2.view.imp

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.autolua.autolua2.R
import com.autolua.autolua2.view.FloatController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

@SuppressLint("ClickableViewAccessibility")
class FloatControllerImp private constructor() : FloatController {

  private enum class DockSide { LEFT, RIGHT }

  companion object {
    val instance by lazy { FloatControllerImp() }
    private const val TAG = "FloatWindow"
    private const val PREFS_NAME = "autolua2_float_prefs"
    private const val DEFAULT_Y_RATIO = 0.38f
    private const val AUTO_HIDE_DELAY_MS = 3500L
    private const val IDLE_ALPHA = 0.48f
    private const val EDGE_TUCK_RATIO = 0.40f
  }

  private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val mainHandler = Handler(Looper.getMainLooper())

  private lateinit var appContext: Context
  private lateinit var windowManager: WindowManager
  private lateinit var prefs: SharedPreferences
  private lateinit var logDrawer: FloatLogDrawer

  private var ballSizePx = 0
  private var density = 1f
  private fun Int.dp(): Int = (this * density + 0.5f).toInt()
  private fun Float.dpF(): Float = this * density

  private lateinit var ballRoot: FrameLayout
  private lateinit var ballCircle: FrameLayout
  private lateinit var ballBg: GradientDrawable
  private lateinit var ballIcon: ImageView
  private lateinit var badgeView: TextView
  private lateinit var debugDot: View

  private lateinit var menuRoot: LinearLayout
  private var menuShowing = false

  private lateinit var hudView: TextView
  private var hudShowing = false

  private lateinit var hideZoneView: TextView
  private lateinit var hideZoneBg: GradientDrawable
  private var hideZoneShowing = false
  private var hoveringHideZone = false

  @Volatile
  private var showing = false
  @Volatile
  private var state = FloatController.State.IDLE
  @Volatile
  private var badgeCount = 0
  @Volatile
  private var debugMode = false
  @Volatile
  private var debugConnected = false
  @Volatile
  private var clickListener: ((FloatController.State) -> Unit)? = null
  @Volatile
  private var actionListener: ((FloatController.Action, FloatController.State) -> Unit)? = null

  private var dockSide = DockSide.RIGHT
  private var yRatio = DEFAULT_Y_RATIO
  private var defaultDockSide = DockSide.RIGHT
  private var defaultYRatio = DEFAULT_Y_RATIO
  private var autoHideDelayMs = AUTO_HIDE_DELAY_MS
  private var idleAlpha = IDLE_ALPHA
  @Volatile
  private var hudEnabled = true
  @Volatile
  private var customIdleIconResId: Int = 0
  @Volatile
  private var customIdleIconBitmap: android.graphics.Bitmap? = null
  private var isDragging = false
  private var isTucked = false
  private var snapAnimator: ValueAnimator? = null
  private var pulseAnimator: ObjectAnimator? = null

  private val autoHideRunnable = Runnable {
    if (showing && !menuShowing && !isDragging) {
      tuckToEdge(animated = true)
    }
  }

  private val ballParams = WindowManager.LayoutParams().apply {
    type = overlayType()
    format = PixelFormat.RGBA_8888
    gravity = Gravity.START or Gravity.TOP
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
      WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
  }

  private val menuParams = WindowManager.LayoutParams().apply {
    type = overlayType()
    format = PixelFormat.RGBA_8888
    gravity = Gravity.START or Gravity.TOP
    width = WindowManager.LayoutParams.WRAP_CONTENT
    height = WindowManager.LayoutParams.WRAP_CONTENT
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
      WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
  }

  private val hudParams = WindowManager.LayoutParams().apply {
    type = overlayType()
    format = PixelFormat.RGBA_8888
    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
    width = WindowManager.LayoutParams.WRAP_CONTENT
    height = WindowManager.LayoutParams.WRAP_CONTENT
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
      WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
  }

  private val hideZoneParams = WindowManager.LayoutParams().apply {
    type = overlayType()
    format = PixelFormat.RGBA_8888
    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    width = WindowManager.LayoutParams.WRAP_CONTENT
    height = WindowManager.LayoutParams.WRAP_CONTENT
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
      WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
  }

  private fun overlayType(): Int {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
      @Suppress("DEPRECATION")
      WindowManager.LayoutParams.TYPE_PHONE
    }
  }

  fun setDebugMode(enabled: Boolean) {
    debugMode = enabled
    if (::appContext.isInitialized) {
      uiScope.launch {
        updateBallVisual()
        if (menuShowing) rebuildMenuItems()
      }
    }
  }

  fun applyDefaults(
    dockSideName: String = "right",
    yRatioDefault: Float = DEFAULT_Y_RATIO,
    autoHideMs: Long = AUTO_HIDE_DELAY_MS,
    idleAlphaDefault: Float = IDLE_ALPHA,
    hudEnabledDefault: Boolean = true,
    customIconResId: Int = 0,
    customIconBitmap: android.graphics.Bitmap? = null
  ) {
    defaultDockSide = if (dockSideName.equals("left", ignoreCase = true)) DockSide.LEFT else DockSide.RIGHT
    defaultYRatio = yRatioDefault.coerceIn(0f, 1f)
    autoHideDelayMs = autoHideMs.coerceAtLeast(0L)
    idleAlpha = idleAlphaDefault.coerceIn(0.1f, 1f)
    hudEnabled = hudEnabledDefault
    customIdleIconResId = customIconResId
    customIdleIconBitmap = customIconBitmap
    if (::appContext.isInitialized) {
      uiScope.launch {
        loadSavedDock()
        if (!hudEnabled) hideHudInternal()
        updateBallVisual()
        if (showing) {
          applyDockToBallParams()
          safeUpdateBall()
        }
      }
    }
  }

  fun init(context: Context, imageDiameterDp: Int = 46) {
    if (::appContext.isInitialized) return
    appContext = context.applicationContext
    density = Resources.getSystem().displayMetrics.density
    windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val safeDp = imageDiameterDp.coerceIn(40, 56)
    ballSizePx = safeDp.dp()
    val containerPad = 4.dp()
    ballParams.width = ballSizePx + containerPad * 2
    ballParams.height = ballSizePx + containerPad * 2

    buildBallView(containerPad)
    buildMenuView()
    buildHudView()
    buildHideZoneView()

    logDrawer = FloatLogDrawer(
      context = appContext,
      windowManager = windowManager,
      uiScope = uiScope,
      usableSizeProvider = {
        val (w, h, _, _) = getUsableMetrics()
        w to h
      },
      onVisibilityChanged = { visible ->
        if (visible) {
          badgeCount = 0
          updateBallVisual()
        }
      }
    )

    loadSavedDock()
    updateBallVisual()
  }

  private fun buildBallView(pad: Int) {
    ballRoot = FrameLayout(appContext).apply {
      clipChildren = false
      clipToPadding = false
    }

    ballBg = GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(Color.parseColor("#E0161A22"))
      setStroke(2.dp(), Color.parseColor("#CBD5E1"))
    }

    ballCircle = FrameLayout(appContext).apply {
      background = ballBg
      elevation = 6f.dpF()
      layoutParams = FrameLayout.LayoutParams(ballSizePx, ballSizePx, Gravity.CENTER)
    }

    ballIcon = ImageView(appContext).apply {
      scaleType = ImageView.ScaleType.FIT_CENTER
      setImageResource(R.drawable.start_engine)
      val iconPx = (ballSizePx * 0.48f).toInt()
      layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
    }
    ballCircle.addView(ballIcon)
    ballRoot.addView(ballCircle)

    badgeView = TextView(appContext).apply {
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
      typeface = Typeface.DEFAULT_BOLD
      gravity = Gravity.CENTER
      minWidth = 15.dp()
      setPadding(3.dp(), 0, 3.dp(), 0)
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#EF4444"))
        cornerRadius = 8f.dpF()
        setStroke(1.dp(), Color.parseColor("#E0161A22"))
      }
      visibility = View.GONE
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT,
        15.dp(),
        Gravity.END or Gravity.TOP
      ).apply {
        marginEnd = (pad / 2).coerceAtLeast(1)
        topMargin = (pad / 2).coerceAtLeast(1)
      }
    }
    ballRoot.addView(badgeView)

    debugDot = View(appContext).apply {
      background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor("#22C55E"))
        setStroke(1.dp(), Color.parseColor("#E0161A22"))
      }
      visibility = View.GONE
      layoutParams = FrameLayout.LayoutParams(8.dp(), 8.dp(), Gravity.START or Gravity.BOTTOM).apply {
        marginStart = pad + 2.dp()
        bottomMargin = pad + 2.dp()
      }
    }
    ballRoot.addView(debugDot)

    val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
    var downRawX = 0f
    var downRawY = 0f
    var lastRawX = 0f
    var lastRawY = 0f

    ballRoot.setOnTouchListener { v, ev ->
      when (ev.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          snapAnimator?.cancel()
          cancelAutoHide()
          wakeFromTuck(animated = true)
          downRawX = ev.rawX
          downRawY = ev.rawY
          lastRawX = downRawX
          lastRawY = downRawY
          isDragging = false
          hoveringHideZone = false
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val dxTotal = ev.rawX - downRawX
          val dyTotal = ev.rawY - downRawY
          if (!isDragging && (abs(dxTotal) > touchSlop || abs(dyTotal) > touchSlop)) {
            isDragging = true
            collapseMenuInternal()
            showHideZone()
          }
          if (isDragging) {
            val (usableW, usableH, insetL, insetT) = getUsableMetrics()
            val maxX = insetL + (usableW - ballParams.width).coerceAtLeast(0)
            val maxY = insetT + (usableH - ballParams.height).coerceAtLeast(0)
            ballParams.x = (ballParams.x + (ev.rawX - lastRawX).toInt()).coerceIn(insetL, maxX)
            ballParams.y = (ballParams.y + (ev.rawY - lastRawY).toInt()).coerceIn(insetT, maxY)
            lastRawX = ev.rawX
            lastRawY = ev.rawY
            safeUpdateBall()
            updateHideZoneHover(ev.rawX, ev.rawY, usableW, usableH, insetL, insetT)
          }
          true
        }
        MotionEvent.ACTION_UP -> {
          val wasDragging = isDragging
          val dropToHide = hoveringHideZone
          isDragging = false
          hoveringHideZone = false
          hideHideZone()
          if (!wasDragging) {
            v.performClick()
            toggleMenuInternal()
          } else if (dropToHide) {
            hideInternal()
            Toast.makeText(appContext, "悬浮球已隐藏，可在通知栏点击「显示悬浮球」恢复", Toast.LENGTH_SHORT).show()
          } else {
            snapAndPersist()
            scheduleAutoHide()
          }
          true
        }
        MotionEvent.ACTION_CANCEL -> {
          isDragging = false
          hoveringHideZone = false
          hideHideZone()
          snapAndPersist()
          scheduleAutoHide()
          true
        }
        else -> false
      }
    }
  }

  private fun buildMenuView() {
    menuRoot = LinearLayout(appContext).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(6.dp(), 5.dp(), 6.dp(), 5.dp())
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#EB161B24"))
        cornerRadius = 24f.dpF()
        setStroke(1.dp(), Color.parseColor("#38FFFFFF"))
      }
      elevation = 8f.dpF()
      setOnTouchListener { _, ev ->
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
          collapseMenuInternal()
          scheduleAutoHide()
          true
        } else {
          false
        }
      }
    }
  }

  private fun buildHudView() {
    hudView = TextView(appContext).apply {
      setTextColor(Color.parseColor("#F8FAFC"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      setPadding(12.dp(), 5.dp(), 12.dp(), 5.dp())
      maxLines = 2
      gravity = Gravity.CENTER
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#BD12161E"))
        cornerRadius = 14f.dpF()
        setStroke(1.dp(), Color.parseColor("#33FFFFFF"))
      }
      elevation = 4f.dpF()
    }
  }

  private fun buildHideZoneView() {
    hideZoneBg = GradientDrawable().apply {
      setColor(Color.parseColor("#CC1F242E"))
      cornerRadius = 20f.dpF()
      setStroke(1.dp(), Color.parseColor("#44FFFFFF"))
    }
    hideZoneView = TextView(appContext).apply {
      text = "✕ 拖到此处隐藏"
      setTextColor(Color.parseColor("#E2E8F0"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      setPadding(16.dp(), 8.dp(), 16.dp(), 8.dp())
      background = hideZoneBg
      elevation = 6f.dpF()
    }
  }

  private data class UsableMetrics(val width: Int, val height: Int, val insetLeft: Int, val insetTop: Int)

  private fun getUsableMetrics(): UsableMetrics {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val metrics = windowManager.currentWindowMetrics
      val bounds = metrics.bounds
      val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
      )
      val w = (bounds.width() - insets.left - insets.right).coerceAtLeast(ballParams.width)
      val h = (bounds.height() - insets.top - insets.bottom).coerceAtLeast(ballParams.height)
      return UsableMetrics(w, h, insets.left, insets.top)
    }
    val dm = Resources.getSystem().displayMetrics
    return UsableMetrics(
      dm.widthPixels.coerceAtLeast(ballParams.width),
      dm.heightPixels.coerceAtLeast(ballParams.height),
      0,
      0
    )
  }

  private fun isLandscape(): Boolean {
    return appContext.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
  }

  private fun loadSavedDock() {
    val land = isLandscape()
    val sideKey = if (land) "dock_l" else "dock_p"
    val yKey = if (land) "y_l" else "y_p"
    val rawSide = prefs.getString(sideKey, defaultDockSide.name)
    dockSide = if (rawSide == DockSide.LEFT.name) DockSide.LEFT else DockSide.RIGHT
    yRatio = prefs.getFloat(yKey, defaultYRatio).coerceIn(0f, 1f)
  }

  private fun saveCurrentDock() {
    val land = isLandscape()
    val sideKey = if (land) "dock_l" else "dock_p"
    val yKey = if (land) "y_l" else "y_p"
    prefs.edit()
      .putString(sideKey, dockSide.name)
      .putFloat(yKey, yRatio.coerceIn(0f, 1f))
      .apply()
  }

  private fun applyDockToBallParams() {
    val (w, h, insetL, insetT) = getUsableMetrics()
    val maxY = (h - ballParams.height).coerceAtLeast(0)
    ballParams.x = if (dockSide == DockSide.LEFT) {
      insetL + 2.dp()
    } else {
      insetL + (w - ballParams.width - 2.dp()).coerceAtLeast(0)
    }
    ballParams.y = insetT + (maxY * yRatio.coerceIn(0f, 1f)).toInt()
  }

  private fun snapAndPersist() {
    val (w, h, insetL, insetT) = getUsableMetrics()
    val centerX = ballParams.x + ballParams.width / 2
    dockSide = if (centerX < insetL + w / 2) DockSide.LEFT else DockSide.RIGHT
    val maxY = (h - ballParams.height).coerceAtLeast(1)
    yRatio = ((ballParams.y - insetT).toFloat() / maxY).coerceIn(0f, 1f)
    saveCurrentDock()

    val targetX = if (dockSide == DockSide.LEFT) {
      insetL + 2.dp()
    } else {
      insetL + (w - ballParams.width - 2.dp()).coerceAtLeast(0)
    }
    val startX = ballParams.x
    if (startX == targetX) return
    snapAnimator?.cancel()
    snapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
      duration = 200L
      interpolator = DecelerateInterpolator()
      addUpdateListener { anim ->
        ballParams.x = anim.animatedValue as Int
        safeUpdateBall()
      }
      start()
    }
  }

  private fun scheduleAutoHide() {
    cancelAutoHide()
    if (autoHideDelayMs > 0L) {
      mainHandler.postDelayed(autoHideRunnable, autoHideDelayMs)
    }
  }

  private fun cancelAutoHide() {
    mainHandler.removeCallbacks(autoHideRunnable)
  }

  private fun tuckToEdge(animated: Boolean) {
    if (!showing || isTucked) return
    isTucked = true
    val shift = ballSizePx * EDGE_TUCK_RATIO * if (dockSide == DockSide.LEFT) -1f else 1f
    ballRoot.animate().cancel()
    if (animated) {
      ballRoot.animate()
        .alpha(idleAlpha)
        .translationX(shift)
        .setDuration(220L)
        .start()
    } else {
      ballRoot.alpha = idleAlpha
      ballRoot.translationX = shift
    }
  }

  private fun wakeFromTuck(animated: Boolean) {
    if (!::ballRoot.isInitialized) return
    isTucked = false
    ballRoot.animate().cancel()
    if (animated) {
      ballRoot.animate()
        .alpha(1f)
        .translationX(0f)
        .setDuration(150L)
        .start()
    } else {
      ballRoot.alpha = 1f
      ballRoot.translationX = 0f
    }
  }

  private fun showHideZone() {
    if (hideZoneShowing || !canDrawOverlay()) return
    hideZoneParams.y = 32.dp()
    try {
      windowManager.addView(hideZoneView, hideZoneParams)
      hideZoneShowing = true
    } catch (_: Throwable) {
    }
  }

  private fun hideHideZone() {
    if (!hideZoneShowing) return
    try {
      windowManager.removeView(hideZoneView)
    } catch (_: Throwable) {
    } finally {
      hideZoneShowing = false
      hideZoneBg.setColor(Color.parseColor("#CC1F242E"))
      hideZoneView.setTextColor(Color.parseColor("#E2E8F0"))
    }
  }

  private fun updateHideZoneHover(rawX: Float, rawY: Float, w: Int, h: Int, insetL: Int, insetT: Int) {
    val zoneCenterX = insetL + w / 2f
    val zoneTopY = insetT + h - 88.dp()
    val inside = rawY >= zoneTopY && abs(rawX - zoneCenterX) <= 88.dp()
    if (inside != hoveringHideZone) {
      hoveringHideZone = inside
      if (inside) {
        hideZoneBg.setColor(Color.parseColor("#E6DC2626"))
        hideZoneView.setTextColor(Color.WHITE)
        hideZoneView.text = "✕ 松手隐藏悬浮球"
      } else {
        hideZoneBg.setColor(Color.parseColor("#CC1F242E"))
        hideZoneView.setTextColor(Color.parseColor("#E2E8F0"))
        hideZoneView.text = "✕ 拖到此处隐藏"
      }
    }
  }

  private fun updateBallVisual() {
    if (!::ballCircle.isInitialized) return
    pulseAnimator?.cancel()
    ballCircle.alpha = 1f

    val ringColor: Int
    val iconRes: Int
    val iconTint: Int
    when (state) {
      FloatController.State.IDLE -> {
        ringColor = Color.parseColor("#CBD5E1")
        iconRes = if (debugMode && debugConnected) R.drawable.ic_float_replay else R.drawable.start_engine
        iconTint = Color.WHITE
      }
      FloatController.State.STARTING -> {
        ringColor = Color.parseColor("#38BDF8")
        iconRes = R.drawable.start_engine
        iconTint = Color.parseColor("#38BDF8")
        pulseAnimator = ObjectAnimator.ofFloat(ballCircle, "alpha", 1f, 0.55f).apply {
          duration = 550L
          repeatCount = ValueAnimator.INFINITE
          repeatMode = ValueAnimator.REVERSE
          start()
        }
      }
      FloatController.State.RUNNING -> {
        ringColor = Color.parseColor("#22C55E")
        iconRes = R.drawable.stop_engine
        iconTint = Color.parseColor("#4ADE80")
      }
      FloatController.State.PAUSED -> {
        ringColor = Color.parseColor("#F59E0B")
        iconRes = R.drawable.ic_float_pause
        iconTint = Color.parseColor("#FBBF24")
      }
      FloatController.State.ERROR -> {
        ringColor = Color.parseColor("#EF4444")
        iconRes = R.drawable.ic_float_error
        iconTint = Color.parseColor("#F87171")
      }
    }

    ballBg.setStroke(2.dp(), ringColor)
    val customBmp = customIdleIconBitmap
    if (state == FloatController.State.IDLE && !(debugMode && debugConnected) && (customBmp != null || customIdleIconResId != 0)) {
      ballIcon.clearColorFilter()
      if (customBmp != null) {
        ballIcon.setImageBitmap(customBmp)
      } else {
        ballIcon.setImageResource(customIdleIconResId)
      }
    } else {
      ballIcon.setImageResource(iconRes)
      ballIcon.setColorFilter(iconTint)
    }

    if (badgeCount > 0) {
      badgeView.text = if (badgeCount > 99) "99+" else badgeCount.toString()
      badgeView.visibility = View.VISIBLE
    } else {
      badgeView.visibility = View.GONE
    }

    debugDot.visibility = if (debugMode && debugConnected) View.VISIBLE else View.GONE
  }

  private fun rebuildMenuItems() {
    menuRoot.removeAllViews()
    val isActive = state == FloatController.State.RUNNING ||
      state == FloatController.State.STARTING ||
      state == FloatController.State.PAUSED
    val primaryLabel = when {
      isActive -> "停止"
      debugMode -> "重跑"
      else -> "启动"
    }
    val primaryIcon = when {
      isActive -> R.drawable.stop_engine
      debugMode -> R.drawable.ic_float_replay
      else -> R.drawable.start_engine
    }
    val primaryTint = if (isActive) Color.parseColor("#F87171") else Color.parseColor("#4ADE80")
    menuRoot.addView(makeMenuItem(primaryIcon, primaryLabel, primaryTint) {
      dispatchAction(FloatController.Action.START_OR_STOP)
    })

    if (state == FloatController.State.RUNNING || state == FloatController.State.PAUSED) {
      val paused = state == FloatController.State.PAUSED
      menuRoot.addView(
        makeMenuItem(
          if (paused) R.drawable.start_engine else R.drawable.ic_float_pause,
          if (paused) "继续" else "暂停",
          Color.parseColor("#FBBF24")
        ) {
          dispatchAction(FloatController.Action.PAUSE_OR_RESUME)
        }
      )
    }

    menuRoot.addView(
      makeMenuItem(
        R.drawable.ic_float_config,
        if (debugMode) "主页" else "配置",
        Color.parseColor("#93C5FD")
      ) {
        dispatchAction(FloatController.Action.CONFIG)
      }
    )

    val logLabel = if (badgeCount > 0) "日志•" else "日志"
    val logTint = if (badgeCount > 0) Color.parseColor("#F87171") else Color.parseColor("#E2E8F0")
    menuRoot.addView(makeMenuItem(R.drawable.ic_float_log, logLabel, logTint) {
      dispatchAction(FloatController.Action.LOG)
    })

    menuRoot.addView(makeMenuItem(R.drawable.ic_float_hide, "隐藏", Color.parseColor("#94A3B8")) {
      dispatchAction(FloatController.Action.HIDE)
    })
  }

  private fun makeMenuItem(iconRes: Int, label: String, tint: Int, onClick: () -> Unit): View {
    val item = LinearLayout(appContext).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      setPadding(8.dp(), 4.dp(), 8.dp(), 4.dp())
      minimumWidth = 44.dp()
      setOnClickListener {
        collapseMenuInternal()
        scheduleAutoHide()
        onClick()
      }
    }
    val iv = ImageView(appContext).apply {
      setImageResource(iconRes)
      setColorFilter(tint)
      layoutParams = LinearLayout.LayoutParams(18.dp(), 18.dp())
    }
    val tv = TextView(appContext).apply {
      text = label
      setTextColor(Color.parseColor("#F1F5F9"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
      gravity = Gravity.CENTER
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        topMargin = 2.dp()
      }
    }
    item.addView(iv)
    item.addView(tv)
    return item
  }

  private fun dispatchAction(action: FloatController.Action) {
    val actListener = actionListener
    if (actListener != null) {
      actListener.invoke(action, state)
      return
    }
    when (action) {
      FloatController.Action.START_OR_STOP -> clickListener?.invoke(state)
      FloatController.Action.LOG -> toggleLogWindow()
      FloatController.Action.HIDE -> hideInternal()
      else -> {}
    }
  }

  private fun toggleMenuInternal() {
    if (menuShowing) {
      collapseMenuInternal()
      scheduleAutoHide()
    } else {
      expandMenuInternal()
    }
  }

  private fun expandMenuInternal() {
    if (!showing || !canDrawOverlay()) return
    cancelAutoHide()
    wakeFromTuck(animated = true)
    rebuildMenuItems()

    menuRoot.measure(
      View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
      View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
    )
    val menuW = menuRoot.measuredWidth
    val menuH = menuRoot.measuredHeight
    val (usableW, usableH, insetL, insetT) = getUsableMetrics()
    val gap = 6.dp()

    val desiredX = if (dockSide == DockSide.LEFT) {
      ballParams.x + ballParams.width + gap
    } else {
      ballParams.x - menuW - gap
    }
    val desiredY = ballParams.y + (ballParams.height - menuH) / 2
    menuParams.x = desiredX.coerceIn(insetL + 4.dp(), insetL + (usableW - menuW - 4.dp()).coerceAtLeast(0))
    menuParams.y = desiredY.coerceIn(insetT + 4.dp(), insetT + (usableH - menuH - 4.dp()).coerceAtLeast(0))

    try {
      if (menuShowing) {
        windowManager.updateViewLayout(menuRoot, menuParams)
      } else {
        menuRoot.alpha = 0f
        menuRoot.scaleX = 0.88f
        menuRoot.scaleY = 0.88f
        windowManager.addView(menuRoot, menuParams)
        menuShowing = true
        menuRoot.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140L).start()
      }
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to show menu", e)
      menuShowing = false
    }
  }

  private fun collapseMenuInternal() {
    if (!menuShowing) return
    try {
      windowManager.removeView(menuRoot)
    } catch (_: Throwable) {
    } finally {
      menuShowing = false
    }
  }

  private fun safeUpdateBall() {
    if (!showing) return
    try {
      windowManager.updateViewLayout(ballRoot, ballParams)
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to update ball layout", e)
    }
  }

  private fun canDrawOverlay(): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(appContext)
  }

  private fun showInternal() {
    if (!canDrawOverlay()) {
      Log.w(TAG, "Missing SYSTEM_ALERT_WINDOW permission; skipping floating controller")
      Toast.makeText(appContext, "请授予悬浮窗权限以显示悬浮控制球", Toast.LENGTH_SHORT).show()
      return
    }
    loadSavedDock()
    applyDockToBallParams()
    wakeFromTuck(animated = false)
    updateBallVisual()
    try {
      if (showing) {
        windowManager.updateViewLayout(ballRoot, ballParams)
      } else {
        windowManager.addView(ballRoot, ballParams)
        showing = true
      }
      scheduleAutoHide()
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to show floating ball", e)
      showing = false
    }
  }

  private fun hideInternal() {
    cancelAutoHide()
    snapAnimator?.cancel()
    pulseAnimator?.cancel()
    collapseMenuInternal()
    hideHideZone()
    if (showing) {
      try {
        windowManager.removeView(ballRoot)
      } catch (e: Throwable) {
        Log.w(TAG, "Failed to remove floating ball", e)
      } finally {
        showing = false
        isTucked = false
      }
    }
  }

  fun onConfigurationChanged() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      collapseMenuInternal()
      if (!showing) return@launch
      loadSavedDock()
      applyDockToBallParams()
      safeUpdateBall()
      if (isTucked) {
        isTucked = false
        tuckToEdge(animated = false)
      }
    }
  }

  fun toggleLogWindow() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      logDrawer.toggle()
    }
  }

  override fun isShowing(): Boolean = showing

  override fun show() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      if (!showing) showInternal()
    }
  }

  override fun reShow() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      showInternal()
    }
  }

  override fun hide() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      hideInternal()
    }
  }

  override fun hideAll() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      hideInternal()
      hideHudInternal()
      logDrawer.hide()
      ProjectUiOverlay.hide()
    }
  }

  override fun setPosition(x: Int, y: Int) {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      val (w, h, insetL, insetT) = getUsableMetrics()
      dockSide = if (x + ballParams.width / 2 < insetL + w / 2) DockSide.LEFT else DockSide.RIGHT
      val maxY = (h - ballParams.height).coerceAtLeast(1)
      yRatio = ((y - insetT).toFloat() / maxY).coerceIn(0f, 1f)
      saveCurrentDock()
      ballParams.x = x.coerceIn(insetL, insetL + (w - ballParams.width).coerceAtLeast(0))
      ballParams.y = y.coerceIn(insetT, insetT + (h - ballParams.height).coerceAtLeast(0))
      safeUpdateBall()
    }
  }

  override fun setDock(side: String, yRatio: Float) {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      dockSide = if (side.equals("left", ignoreCase = true)) DockSide.LEFT else DockSide.RIGHT
      this@FloatControllerImp.yRatio = yRatio.coerceIn(0f, 1f)
      saveCurrentDock()
      if (showing) {
        applyDockToBallParams()
        safeUpdateBall()
        if (isTucked) {
          isTucked = false
          tuckToEdge(animated = false)
        }
      }
    }
  }

  override fun resetPosition() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      prefs.edit().remove("dock_p").remove("y_p").remove("dock_l").remove("y_l").apply()
      dockSide = defaultDockSide
      yRatio = defaultYRatio
      if (showing) {
        applyDockToBallParams()
        wakeFromTuck(animated = true)
        safeUpdateBall()
        scheduleAutoHide()
      }
    }
  }

  override fun updateState(state: FloatController.State) {
    if (!::appContext.isInitialized) {
      this.state = state
      return
    }
    uiScope.launch {
      if (this@FloatControllerImp.state != state) {
        this@FloatControllerImp.state = state
        updateBallVisual()
        if (menuShowing) {
          rebuildMenuItems()
        }
      }
    }
  }

  override fun setStatusText(text: String) {
    if (!::appContext.isInitialized || !hudEnabled) return
    uiScope.launch {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) {
        hideHudInternal()
        return@launch
      }
      if (!canDrawOverlay()) return@launch
      hudView.text = trimmed
      val (_, _, _, insetT) = getUsableMetrics()
      hudParams.y = insetT + 12.dp()
      try {
        if (hudShowing) {
          windowManager.updateViewLayout(hudView, hudParams)
        } else {
          windowManager.addView(hudView, hudParams)
          hudShowing = true
        }
      } catch (e: Throwable) {
        Log.w(TAG, "Failed to show/update HUD", e)
        hudShowing = false
      }
    }
  }

  private fun hideHudInternal() {
    if (!hudShowing) return
    try {
      windowManager.removeView(hudView)
    } catch (_: Throwable) {
    } finally {
      hudShowing = false
    }
  }

  override fun hideHud() {
    if (!::appContext.isInitialized) return
    uiScope.launch { hideHudInternal() }
  }

  override fun showLogWindow() {
    if (!::appContext.isInitialized) return
    uiScope.launch { logDrawer.show() }
  }

  override fun hideLogWindow() {
    if (!::appContext.isInitialized) return
    uiScope.launch { logDrawer.hide() }
  }

  override fun clearLogs() {
    ScriptLogStore.clear()
    setBadge(0)
  }

  override fun setBadge(count: Int) {
    val safe = count.coerceAtLeast(0)
    if (!::appContext.isInitialized) {
      badgeCount = safe
      return
    }
    uiScope.launch {
      if (badgeCount != safe) {
        badgeCount = safe
        updateBallVisual()
        if (menuShowing) rebuildMenuItems()
      }
    }
  }

  override fun expandMenu() {
    if (!::appContext.isInitialized) return
    uiScope.launch { expandMenuInternal() }
  }

  override fun collapseMenu() {
    if (!::appContext.isInitialized) return
    uiScope.launch {
      collapseMenuInternal()
      scheduleAutoHide()
    }
  }

  override fun setDebugConnected(connected: Boolean) {
    if (!::appContext.isInitialized) {
      debugConnected = connected
      return
    }
    uiScope.launch {
      if (debugConnected != connected) {
        debugConnected = connected
        updateBallVisual()
      }
    }
  }

  override fun setClickListener(listener: (state: FloatController.State) -> Unit) {
    this.clickListener = listener
  }

  override fun setActionListener(listener: (action: FloatController.Action, state: FloatController.State) -> Unit) {
    this.actionListener = listener
  }
}
