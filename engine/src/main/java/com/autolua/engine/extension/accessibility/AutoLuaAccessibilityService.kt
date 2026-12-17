package com.autolua.engine.extension.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.autolua.engine.extension.input.InputManager
import com.autolua.engine.extension.node.NodeHierarchyDumper
import com.autolua.engine.extension.node.UiAutomator
import com.autolua.engine.extension.node.UiObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Optional non-root AccessibilityService providing UI node inspection and gesture input
 * (API 24+) when neither Root nor ADB Shell / Shizuku is available.
 * Dormant unless explicitly enabled by the user in Android Accessibility Settings.
 */
class AutoLuaAccessibilityService : AccessibilityService() {
  override fun onServiceConnected() {
    super.onServiceConnected()
    activeInstance = this
    Log.i(TAG, "AutoLuaAccessibilityService connected")
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    // Nodes are queried on demand via rootInActiveWindow.
  }

  override fun onInterrupt() {
    // No persistent speech/feedback state to interrupt.
  }

  override fun onUnbind(intent: android.content.Intent?): Boolean {
    if (activeInstance === this) {
      activeInstance = null
    }
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    if (activeInstance === this) {
      activeInstance = null
    }
    super.onDestroy()
  }

  companion object {
    private const val TAG = "AutoLuaA11yService"
    @Volatile
    var activeInstance: AutoLuaAccessibilityService? = null
      private set
  }
}

/**
 * UiAutomator implementation backed by AutoLuaAccessibilityService.
 */
class AccessibilityNodeAutomator(
  private val serviceProvider: () -> AutoLuaAccessibilityService? = { AutoLuaAccessibilityService.activeInstance }
) : UiAutomator {
  override fun init(): Boolean = serviceProvider() != null

  override fun getRootInActiveWindow(): UiObject {
    val svc = serviceProvider() ?: throw IllegalStateException("无障碍服务未开启")
    val deadline = SystemClock.uptimeMillis() + 3000L
    while (true) {
      val root = svc.rootInActiveWindow
      if (root != null) return UiObject(root)
      if (Thread.currentThread().isInterrupted) throw RuntimeException("interrupt")
      if (SystemClock.uptimeMillis() >= deadline) {
        throw RuntimeException("getRootInActiveWindow timeout (accessibility)")
      }
      SystemClock.sleep(60)
    }
  }

  override fun setText(text: String): Boolean {
    val svc = serviceProvider() ?: return false
    val root = svc.rootInActiveWindow ?: return false
    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
    val b = Bundle().apply {
      putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    }
    return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
  }

  override fun dumpHierarchyJson(visibleOnly: Boolean): String {
    val svc = serviceProvider() ?: throw IllegalStateException("无障碍服务未开启")
    val root = svc.rootInActiveWindow ?: return ""
    return NodeHierarchyDumper.toJson(root, visibleOnly)
  }

  override fun destroy() {
    // Lifecycle managed by Android system.
  }
}

/**
 * InputManager implementation backed by AccessibilityService.dispatchGesture (API 24+)
 * and performGlobalAction for system navigation keys.
 */
class AccessibilityInputManager(
  private val serviceProvider: () -> AutoLuaAccessibilityService? = { AutoLuaAccessibilityService.activeInstance }
) : InputManager {
  private data class ActiveStroke(
    val id: Int,
    val startMs: Long,
    val points: MutableList<Pair<Float, Float>>
  )

  private val nextId = AtomicInteger(1)
  private val strokes = ConcurrentHashMap<Int, ActiveStroke>()

  override fun syncPointer(state: InputManager.PointerState): Boolean {
    var id = state.id
    val existing = if (id > 0) strokes[id] else null
    if (existing == null) {
      val x = state.x ?: return false
      val y = state.y ?: return false
      if (id <= 0) {
        id = nextId.getAndIncrement()
        state.id = id
      }
      strokes[id] = ActiveStroke(id, SystemClock.uptimeMillis(), mutableListOf(x to y))
      return true
    }
    val last = existing.points.last()
    val nx = state.x ?: last.first
    val ny = state.y ?: last.second
    if (nx != last.first || ny != last.second) {
      existing.points.add(nx to ny)
    }
    return true
  }

  override fun releasePointer(pointerId: Int): Boolean {
    val stroke = strokes.remove(pointerId) ?: return false
    val svc = serviceProvider() ?: return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || stroke.points.isEmpty()) {
      return false
    }
    val path = Path()
    val first = stroke.points[0]
    path.moveTo(first.first.coerceAtLeast(0f), first.second.coerceAtLeast(0f))
    for (i in 1 until stroke.points.size) {
      val pt = stroke.points[i]
      path.lineTo(pt.first.coerceAtLeast(0f), pt.second.coerceAtLeast(0f))
    }
    val elapsed = (SystemClock.uptimeMillis() - stroke.startMs).coerceIn(40L, 10_000L)
    val duration = if (stroke.points.size == 1) elapsed.coerceIn(40L, 2000L) else elapsed.coerceAtLeast(80L)
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
      .build()
    val latch = CountDownLatch(1)
    val ok = AtomicBoolean(false)
    val dispatched = svc.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription?) {
        ok.set(true)
        latch.countDown()
      }

      override fun onCancelled(gestureDescription: GestureDescription?) {
        ok.set(false)
        latch.countDown()
      }
    }, null)
    if (!dispatched) return false
    runCatching { latch.await(duration + 1500L, TimeUnit.MILLISECONDS) }
    return ok.get()
  }

  override fun keyDown(keyCode: Int): Boolean {
    val svc = serviceProvider() ?: return false
    val globalAction = when (keyCode) {
      KeyEvent.KEYCODE_BACK -> AccessibilityService.GLOBAL_ACTION_BACK
      KeyEvent.KEYCODE_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
      KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_MENU -> AccessibilityService.GLOBAL_ACTION_RECENTS
      KeyEvent.KEYCODE_POWER -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
      } else -1
      else -> -1
    }
    if (globalAction < 0) return false
    return svc.performGlobalAction(globalAction)
  }

  override fun keyUp(keyCode: Int): Boolean = true

  override fun releaseAllDown() {
    for (id in strokes.keys.toList()) {
      releasePointer(id)
    }
  }
}
