package com.autolua.engine.core.backend

import com.autolua.engine.extension.display.Display
import com.autolua.engine.extension.input.InputManager
import com.autolua.engine.extension.node.UiAutomator

/**
 * Execution privilege/backend mode for the automation engine.
 */
enum class ExecutionMode(val id: String, val displayName: String) {
  AUTO("auto", "自动选择"),
  ROOT("root", "Root (su)"),
  ADB_SHELL("adb_shell", "ADB Shell (UID 2000)"),
  SHIZUKU("shizuku", "Shizuku"),
  ACCESSIBILITY("accessibility", "无障碍免 Root");

  companion object {
    fun fromId(raw: String?): ExecutionMode {
      return entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
  }
}

interface CaptureStrategy {
  val name: String
  fun isAvailable(): Boolean
  fun createDisplay(): Display
}

interface InputStrategy {
  val name: String
  fun isAvailable(): Boolean
  fun createInputManager(): InputManager
}

interface NodeStrategy {
  val name: String
  fun isAvailable(): Boolean
  fun createUiAutomator(): UiAutomator
}
