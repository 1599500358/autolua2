package com.autolua.engine.core.backend

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import com.autolua.engine.core.root.RootProcessStarter
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Listens on an abstract-namespace Unix Domain Socket so an externally launched
 * `adb shell` (UID 2000) or Shizuku `app_process` Server can connect back to the app
 * without requiring Root (`su`).
 */
object AdbShellEngineConnector {
  private const val TAG = "AdbShellConnector"
  private val serverSocketRef = AtomicReference<LocalServerSocket?>(null)
  private val pendingSocketRef = AtomicReference<LocalSocket?>(null)
  private val acceptThreadRef = AtomicReference<Thread?>(null)
  private val acceptListeners = CopyOnWriteArrayList<Runnable>()

  fun hasPendingSocket(): Boolean = pendingSocketRef.get() != null

  fun addOnSocketAcceptedListener(listener: Runnable): () -> Unit {
    acceptListeners.add(listener)
    return { acceptListeners.remove(listener) }
  }

  fun socketNameFor(context: Context): String {
    val safePkg = context.packageName.replace(Regex("[^a-zA-Z0-9_.]"), "_")
    return "autolua2_shell_$safePkg"
  }

  private fun resolveLibPath(context: Context): String {
    val nativeDir = context.applicationInfo.nativeLibraryDir
    if (!nativeDir.isNullOrBlank() && File(nativeDir).isDirectory) {
      return nativeDir
    }
    val apk = context.packageCodePath
    return apk.substringBeforeLast('/') + "/lib/arm64"
  }

  fun getActivationCommand(context: Context): String {
    return RootProcessStarter.buildAdbShellCommand(
      packagePath = context.packageCodePath,
      libPath = resolveLibPath(context),
      socketName = socketNameFor(context)
    )
  }

  @Synchronized
  fun ensureListening(context: Context): Boolean {
    if (serverSocketRef.get() != null) return true
    val name = socketNameFor(context)
    return try {
      val server = LocalServerSocket(name)
      serverSocketRef.set(server)
      val t = Thread({
        Log.i(TAG, "Listening for ADB shell / Shizuku engine on @$name")
        while (serverSocketRef.get() === server) {
          try {
            val sock = server.accept()
            val prev = pendingSocketRef.getAndSet(sock)
            runCatching { prev?.close() }
            Log.i(TAG, "Accepted privileged engine socket on @$name")
            for (listener in acceptListeners) {
              runCatching { listener.run() }
            }
          } catch (_: Throwable) {
            break
          }
        }
      }, "AutoLua-ShellAccept").apply { isDaemon = true }
      acceptThreadRef.set(t)
      t.start()
      true
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to bind ADB shell LocalServerSocket (@$name): ${t.message}")
      false
    }
  }

  fun consumePendingSocket(): LocalSocket? = pendingSocketRef.getAndSet(null)

  fun waitForSocket(context: Context, timeoutMs: Long): LocalSocket? {
    consumePendingSocket()?.let { return it }
    if (!ensureListening(context)) return null
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      consumePendingSocket()?.let { return it }
      try {
        CountDownLatch(1).await(100, TimeUnit.MILLISECONDS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        break
      }
    }
    return consumePendingSocket()
  }

  @Synchronized
  fun stop() {
    runCatching { serverSocketRef.getAndSet(null)?.close() }
    runCatching { pendingSocketRef.getAndSet(null)?.close() }
    acceptThreadRef.getAndSet(null)?.interrupt()
  }
}
