package com.autolua.engine.core.backend

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.autolua.engine.core.root.RootProcessStarter
import com.autolua.engine.core.root.Server

/**
 * Zero-dependency reflection bridge for Shizuku (optional runtime integration).
 * Allows launching the privileged AutoLua2 Server process under UID 2000 (or 0) via Shizuku
 * without adding external Maven artifacts to standalone builds.
 */
object ShizukuBridge {
  private const val TAG = "ShizukuBridge"
  private const val SHIZUKU_MANAGER_PKG = "moe.shizuku.privileged.api"
  private const val SHIZUKU_CLASS = "rikka.shizuku.Shizuku"

  fun isInstalled(context: Context): Boolean {
    return try {
      context.packageManager.getPackageInfo(SHIZUKU_MANAGER_PKG, 0)
      true
    } catch (_: Throwable) {
      false
    }
  }

  private fun shizukuClass(): Class<*>? {
    return try {
      Class.forName(SHIZUKU_CLASS)
    } catch (_: Throwable) {
      null
    }
  }

  fun isBinderAlive(): Boolean {
    val cls = shizukuClass() ?: return false
    return runCatching { cls.getMethod("pingBinder").invoke(null) as? Boolean ?: false }.getOrDefault(false)
  }

  fun hasPermission(): Boolean {
    val cls = shizukuClass() ?: return false
    if (!isBinderAlive()) return false
    return runCatching {
      val res = cls.getMethod("checkSelfPermission").invoke(null) as? Int
      res == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
  }

  fun requestPermission(requestCode: Int = 9001): Boolean {
    val cls = shizukuClass() ?: return false
    if (!isBinderAlive()) return false
    return runCatching {
      cls.getMethod("requestPermission", Int::class.javaPrimitiveType).invoke(null, requestCode)
      true
    }.getOrDefault(false)
  }

  /**
   * Spawns a privileged shell process via Shizuku.newProcess and launches Server.
   * Returns null if Shizuku API is not present, binder is dead, or permission is not granted.
   */
  fun startServerProcess(packagePath: String, socketName: String): Process? {
    val cls = shizukuClass() ?: return null
    if (!hasPermission()) return null
    return try {
      val method = cls.getDeclaredMethod(
        "newProcess",
        Array<String>::class.java,
        Array<String>::class.java,
        String::class.java
      )
      method.isAccessible = true
      val starter = RootProcessStarter()
        .setPackagePath(packagePath)
        .setStartClass(Server::class.java)
        .setArgs(listOf("--socket=$socketName", "--socket-only"))
      val cmd = starter.buildCommandLine()
      val proc = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
      if (proc != null) {
        Log.i(TAG, "Spawned privileged Server process via Shizuku")
      }
      proc
    } catch (t: Throwable) {
      Log.w(TAG, "Shizuku.newProcess failed: ${t.message}")
      null
    }
  }
}
