package com.autolua.engine.extension.node

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Serializes an AccessibilityNodeInfo hierarchy into JSON matching Studio's UiNodeInfo model.
 */
object NodeHierarchyDumper {
  private const val MAX_DEPTH = 48
  private const val MAX_NODES = 2500

  fun toJson(root: AccessibilityNodeInfo?, visibleOnly: Boolean = false): String {
    if (root == null) return ""
    val counter = intArrayOf(0)
    val obj = serializeNode(root, 0, 0, visibleOnly, counter) ?: return ""
    return obj.toString()
  }

  private fun serializeNode(
    node: AccessibilityNodeInfo,
    index: Int,
    depth: Int,
    visibleOnly: Boolean,
    counter: IntArray
  ): JSONObject? {
    if (depth > MAX_DEPTH || counter[0] >= MAX_NODES) return null
    val isVisible = runCatching { node.isVisibleToUser }.getOrDefault(true)
    if (visibleOnly && !isVisible && depth > 0) return null
    counter[0]++

    val rect = Rect()
    node.getBoundsInScreen(rect)
    val bounds = JSONObject()
      .put("left", rect.left)
      .put("top", rect.top)
      .put("right", rect.right)
      .put("bottom", rect.bottom)

    val childrenArr = JSONArray()
    val count = node.childCount
    for (i in 0 until count) {
      if (counter[0] >= MAX_NODES) break
      val child = try {
        node.getChild(i)
      } catch (_: Throwable) {
        null
      } ?: continue
      try {
        val childObj = serializeNode(child, i, depth + 1, visibleOnly, counter)
        if (childObj != null) {
          childrenArr.put(childObj)
        }
      } finally {
        @Suppress("DEPRECATION")
        runCatching { child.recycle() }
      }
    }

    return JSONObject()
      .put("index", index)
      .put("text", node.text?.toString() ?: "")
      .put("contentDesc", node.contentDescription?.toString() ?: "")
      .put("resourceId", node.viewIdResourceName ?: "")
      .put("className", node.className?.toString() ?: "")
      .put("packageName", node.packageName?.toString() ?: "")
      .put("bounds", bounds)
      .put("clickable", node.isClickable)
      .put("enabled", node.isEnabled)
      .put("checked", node.isChecked)
      .put("scrollable", node.isScrollable)
      .put("focusable", node.isFocusable)
      .put("children", childrenArr)
  }
}
