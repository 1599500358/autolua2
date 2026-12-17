package com.autolua.engine.extension.node

interface UiAutomator {
  fun init():Boolean
  fun getRootInActiveWindow():UiObject
  fun setText(text:String):Boolean
  fun destroy()
  fun dumpHierarchyJson(visibleOnly: Boolean = false): String {
    val root = getRootInActiveWindow()
    return try {
      NodeHierarchyDumper.toJson(root.node, visibleOnly)
    } finally {
      @Suppress("DEPRECATION")
      runCatching { root.node.recycle() }
    }
  }
}