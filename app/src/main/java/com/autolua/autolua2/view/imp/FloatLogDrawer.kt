package com.autolua.autolua2.view.imp

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@SuppressLint("ClickableViewAccessibility")
internal class FloatLogDrawer(
  private val context: Context,
  private val windowManager: WindowManager,
  private val uiScope: CoroutineScope,
  private val usableSizeProvider: () -> Pair<Int, Int>,
  private val onVisibilityChanged: (Boolean) -> Unit
) {
  companion object {
    private const val TAG = "FloatLogDrawer"
    private const val MAX_VISIBLE_LINES = 260
  }

  private val density = context.resources.displayMetrics.density
  private fun Int.dp(): Int = (this * density + 0.5f).toInt()
  private fun Float.dpF(): Float = this * density

  @Volatile
  var isShowing: Boolean = false
    private set

  private var autoScroll = true
  private var errorsOnly = false

  private val root = FrameLayout(context)
  private val logText = TextView(context)
  private val scrollView = ScrollView(context)
  private val btnFilter = makeHeaderChip("全部")
  private val btnScroll = makeHeaderChip("跟随")

  private val params = WindowManager.LayoutParams().apply {
    type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
      @Suppress("DEPRECATION")
      WindowManager.LayoutParams.TYPE_PHONE
    }
    format = PixelFormat.RGBA_8888
    gravity = Gravity.START or Gravity.TOP
    flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
      WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    width = 300.dp()
    height = 220.dp()
    x = 16.dp()
    y = 96.dp()
  }

  private val appendListener: (ScriptLogStore.Entry) -> Unit = { entry ->
    uiScope.launch {
      if (!isShowing) return@launch
      if (errorsOnly && entry.level < 3) return@launch
      rebuildText()
    }
  }

  private val clearListener: () -> Unit = {
    uiScope.launch {
      if (!isShowing) return@launch
      logText.text = "暂无日志"
    }
  }

  init {
    root.background = GradientDrawable().apply {
      setColor(Color.parseColor("#EB12161E"))
      cornerRadius = 14f.dpF()
      setStroke(1.dp(), Color.parseColor("#33FFFFFF"))
    }
    root.elevation = 10f.dpF()

    val column = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }

    val header = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(10.dp(), 6.dp(), 8.dp(), 6.dp())
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#FF1B212D"))
        cornerRadii = floatArrayOf(
          14f.dpF(), 14f.dpF(),
          14f.dpF(), 14f.dpF(),
          0f, 0f, 0f, 0f
        )
      }
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      )
    }

    val title = TextView(context).apply {
      text = "运行日志"
      setTextColor(Color.parseColor("#F1F5F9"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.DEFAULT_BOLD
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    header.addView(title)

    btnFilter.setOnClickListener {
      errorsOnly = !errorsOnly
      btnFilter.text = if (errorsOnly) "仅错" else "全部"
      btnFilter.setTextColor(if (errorsOnly) Color.parseColor("#F87171") else Color.parseColor("#CBD5E1"))
      rebuildText()
    }
    btnScroll.setOnClickListener {
      autoScroll = !autoScroll
      btnScroll.text = if (autoScroll) "跟随" else "暂停"
      btnScroll.setTextColor(if (autoScroll) Color.parseColor("#4ADE80") else Color.parseColor("#FBBF24"))
      if (autoScroll) scrollToBottom()
    }
    val btnCopy = makeHeaderChip("复制").apply {
      setOnClickListener {
        val text = ScriptLogStore.exportAllText()
        if (text.isEmpty()) {
          Toast.makeText(context, "暂无日志可复制", Toast.LENGTH_SHORT).show()
          return@setOnClickListener
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("AutoLua2 Logs", text))
        Toast.makeText(context, "已复制日志到剪贴板", Toast.LENGTH_SHORT).show()
      }
    }
    val btnClear = makeHeaderChip("清空").apply {
      setOnClickListener { ScriptLogStore.clear() }
    }
    val btnClose = makeHeaderChip("✕").apply {
      setTextColor(Color.parseColor("#F87171"))
      setOnClickListener { hide() }
    }

    header.addView(btnFilter)
    header.addView(btnScroll)
    header.addView(btnCopy)
    header.addView(btnClear)
    header.addView(btnClose)
    attachDragMove(header)
    column.addView(header)

    logText.apply {
      setTextColor(Color.parseColor("#CBD5E1"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      typeface = Typeface.MONOSPACE
      setLineSpacing(2f.dpF(), 1.0f)
      setPadding(10.dp(), 8.dp(), 10.dp(), 14.dp())
      text = "暂无日志"
    }
    scrollView.apply {
      isVerticalScrollBarEnabled = true
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        0,
        1f
      )
      addView(
        logText,
        FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.MATCH_PARENT,
          FrameLayout.LayoutParams.WRAP_CONTENT
        )
      )
    }
    column.addView(scrollView)
    root.addView(column)

    val resizeHandle = TextView(context).apply {
      text = "◢"
      setTextColor(Color.parseColor("#66FFFFFF"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      gravity = Gravity.CENTER
      layoutParams = FrameLayout.LayoutParams(22.dp(), 22.dp(), Gravity.END or Gravity.BOTTOM)
    }
    attachDragResize(resizeHandle)
    root.addView(resizeHandle)
  }

  private fun makeHeaderChip(label: String): TextView {
    return TextView(context).apply {
      text = label
      setTextColor(Color.parseColor("#CBD5E1"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      setPadding(6.dp(), 3.dp(), 6.dp(), 3.dp())
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#22FFFFFF"))
        cornerRadius = 6f.dpF()
      }
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        marginStart = 4.dp()
      }
    }
  }

  private fun attachDragMove(target: View) {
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
          val (sw, sh) = usableSizeProvider()
          params.x = (params.x + (ev.rawX - lastX).toInt()).coerceIn(0, (sw - params.width).coerceAtLeast(0))
          params.y = (params.y + (ev.rawY - lastY).toInt()).coerceIn(0, (sh - params.height).coerceAtLeast(0))
          lastX = ev.rawX
          lastY = ev.rawY
          safeUpdateLayout()
          true
        }
        else -> false
      }
    }
  }

  private fun attachDragResize(target: View) {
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
          val (sw, sh) = usableSizeProvider()
          val maxW = (sw * 0.94f).toInt().coerceAtLeast(220.dp())
          val maxH = (sh * 0.72f).toInt().coerceAtLeast(130.dp())
          params.width = (params.width + (ev.rawX - lastX).toInt()).coerceIn(220.dp(), maxW)
          params.height = (params.height + (ev.rawY - lastY).toInt()).coerceIn(130.dp(), maxH)
          params.x = params.x.coerceIn(0, (sw - params.width).coerceAtLeast(0))
          params.y = params.y.coerceIn(0, (sh - params.height).coerceAtLeast(0))
          lastX = ev.rawX
          lastY = ev.rawY
          safeUpdateLayout()
          true
        }
        else -> false
      }
    }
  }

  private fun canDrawOverlay(): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
  }

  fun show() {
    if (isShowing || !canDrawOverlay()) return
    val (sw, sh) = usableSizeProvider()
    params.width = params.width.coerceIn(220.dp(), (sw * 0.90f).toInt().coerceAtLeast(220.dp()))
    params.height = params.height.coerceIn(130.dp(), (sh * 0.45f).toInt().coerceAtLeast(130.dp()))
    params.x = ((sw - params.width) / 2).coerceAtLeast(0)
    params.y = (sh - params.height - 64.dp()).coerceAtLeast(24.dp())
    try {
      windowManager.addView(root, params)
      isShowing = true
      ScriptLogStore.resetUnreadErrors()
      ScriptLogStore.addAppendListener(appendListener)
      ScriptLogStore.addClearListener(clearListener)
      rebuildText()
      onVisibilityChanged(true)
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to show log drawer", e)
      isShowing = false
    }
  }

  fun hide() {
    if (!isShowing) return
    ScriptLogStore.removeAppendListener(appendListener)
    ScriptLogStore.removeClearListener(clearListener)
    try {
      windowManager.removeView(root)
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to hide log drawer", e)
    } finally {
      isShowing = false
      onVisibilityChanged(false)
    }
  }

  fun toggle() {
    if (isShowing) hide() else show()
  }

  private fun safeUpdateLayout() {
    if (!isShowing) return
    try {
      windowManager.updateViewLayout(root, params)
    } catch (_: Throwable) {
    }
  }

  private fun rebuildText() {
    val all = ScriptLogStore.snapshot()
    val filtered = if (errorsOnly) all.filter { it.level >= 3 } else all
    val tail = if (filtered.size > MAX_VISIBLE_LINES) {
      filtered.subList(filtered.size - MAX_VISIBLE_LINES, filtered.size)
    } else {
      filtered
    }
    if (tail.isEmpty()) {
      logText.text = if (errorsOnly) "暂无错误日志" else "暂无日志"
      return
    }
    val sb = SpannableStringBuilder()
    for ((idx, entry) in tail.withIndex()) {
      if (idx > 0) sb.append('\n')
      val tsStart = sb.length
      sb.append(ScriptLogStore.formatShortTime(entry.timestampMs)).append(' ')
      sb.setSpan(
        ForegroundColorSpan(Color.parseColor("#64748B")),
        tsStart,
        sb.length,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
      )
      val bodyStart = sb.length
      val tag = ScriptLogStore.levelTag(entry.level)
      val loc = if (entry.source.isNotEmpty() && entry.line > 0 && entry.level >= 2) {
        "${entry.source}:${entry.line} "
      } else ""
      sb.append(tag).append(' ').append(loc).append(entry.message)
      val color = when (entry.level) {
        0 -> Color.parseColor("#94A3B8")
        2 -> Color.parseColor("#FBBF24")
        3 -> Color.parseColor("#F87171")
        else -> Color.parseColor("#E2E8F0")
      }
      sb.setSpan(
        ForegroundColorSpan(color),
        bodyStart,
        sb.length,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
      )
    }
    logText.text = sb
    if (autoScroll) scrollToBottom()
  }

  private fun scrollToBottom() {
    scrollView.post {
      scrollView.fullScroll(View.FOCUS_DOWN)
    }
  }
}
