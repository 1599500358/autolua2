package com.autolua.engine.core.root

import android.util.Log
import java.io.File

class RootProcessStarter {
  private var shellCommand: String = "su"
  private var packagePath: String = ""
  private var processName: String = ""
  private var targetClassName: String = ""
  private var extraArgs: List<String> = emptyList()

  private fun startShellProcess(): Process? {
    return try {
      Runtime.getRuntime().exec(arrayOf(shellCommand))
    } catch (e: Exception) {
      Log.e("RootProcessStarter", "Start shell process ($shellCommand) failed", e)
      null
    }
  }

  fun setShellCommand(cmd: String): RootProcessStarter {
    shellCommand = cmd
    return this
  }

  fun setPackagePath(path: String): RootProcessStarter {
    packagePath = path
    return this
  }

  fun setProcessName(name: String): RootProcessStarter {
    processName = name
    return this
  }

  fun setStartClass(clazz: Class<*>): RootProcessStarter {
    targetClassName = clazz.name
    return this
  }

  fun setArgs(args: List<String>): RootProcessStarter {
    extraArgs = args.toList()
    return this
  }

  private fun getLibraryRootPath(): String {
    val root = packagePath.subSequence(0, packagePath.lastIndexOf("/"))
    return "$root/lib/"
  }

  private fun getLibraryPath(): String {
    val root = getLibraryRootPath()
    val file = File(root)
    val files = file.listFiles()
    if (files == null || files.isEmpty()) {
      throw RuntimeException("No library found")
    }
    for (f in files) {
      if (f.name.indexOf("64") > 0) {
        return f.absolutePath
      }
    }
    return files[0].absolutePath
  }

  fun buildCommandLine(): String {
    val command = StringBuilder()
    val libPath = getLibraryPath()
    command.append("export LD_LIBRARY_PATH=\"$libPath:${System.getProperty("java.library.path")}\"\n")
    command.append("export CLASSPATH=$packagePath\n")
    val is64Bit = File(libPath).name.contains("64")
    if (is64Bit) {
      command.append("exec /system/bin/app_process64 /system/bin ")
    } else if (File("/system/bin/app_process32").exists()) {
      command.append("exec /system/bin/app_process32 /system/bin ")
    } else {
      command.append("exec /system/bin/app_process /system/bin ")
    }
    if (processName.isNotEmpty()) {
      command.append("--nice-name=$processName ")
    }
    if (targetClassName.isEmpty()) {
      throw RuntimeException("target class is empty")
    }
    command.append(targetClassName)
    for (arg in extraArgs) {
      command.append(' ').append(arg)
    }
    command.append('\n')
    return command.toString()
  }

  fun start(): Process? {
    val process = startShellProcess()
    if (process != null) {
      val command = buildCommandLine()
      Log.d("RootProcessStarter", "Command: $command")
      process.outputStream.write(command.toByteArray())
      process.outputStream.flush()
    }
    return process
  }

  companion object {
    /**
     * Generates a single-line `adb shell` command that starts the privileged engine server
     * under UID 2000 (shell) and connects back to the app's abstract LocalServerSocket.
     */
    fun buildAdbShellCommand(packagePath: String, libPath: String, socketName: String): String {
      val escapedPath = packagePath.replace("\"", "\\\"")
      val escapedLib = libPath.replace("\"", "\\\"")
      val appProc = if (File(libPath).name.contains("64")) "/system/bin/app_process64" else "/system/bin/app_process"
      return "LD_LIBRARY_PATH=\"$escapedLib\" CLASSPATH=\"$escapedPath\" $appProc /system/bin ${Server::class.java.name} --socket=$socketName --socket-only"
    }
  }
}
