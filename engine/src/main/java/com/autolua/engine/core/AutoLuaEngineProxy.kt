package com.autolua.engine.core

import android.util.Log
import com.autolua.engine.base.LuaContext
import com.autolua.engine.common.Observable
import com.autolua.engine.common.ObservableImpOnMainThread
import kotlinx.coroutines.*
import java.util.concurrent.Executors

class AutoLuaEngineProxy:AutoLuaEngine, Observable<AutoLuaEngine.State> by ObservableImpOnMainThread() {
  @Volatile
  private var engine:AutoLuaEngine? = null
  @Volatile
  private var engineCreator:(()->AutoLuaEngine)? = null

  private val executor = Executors.newSingleThreadExecutor()
  private val customDispatcher = executor.asCoroutineDispatcher()
  private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
    Log.e("AutoLuaEngineProxy", "Uncaught engine coroutine error", throwable)
    errorListener?.invoke(throwable)
  }
  private val customScope = CoroutineScope(SupervisorJob() + customDispatcher + exceptionHandler)

  @Volatile
  private var lastRootDir: String? = null
  @Volatile
  private var initEntryPath: String = "src/init.lua"
  @Volatile
  private var mainEntryPath: String = "src/main.lua"
  @Volatile
  private var lastStartFailed: Boolean = false
  @Volatile
  private var hasReachedRunning: Boolean = false
  @Volatile
  private var intentionallyStopped: Boolean = false
  @Volatile
  private var autoRestartEnabled: Boolean = true
  private val recentRestartTimestamps = ArrayDeque<Long>()
  private var pendingRestartJob: Job? = null
  @Volatile
  private var errorListener: ((Throwable) -> Unit)? = null

  companion object {
    private const val TAG = "AutoLuaEngineProxy"
    private const val MAX_RESTARTS_PER_WINDOW = 3
    private const val RESTART_WINDOW_MS = 60_000L
    val instance by lazy { AutoLuaEngineProxy() }
  }

  init {
    addObserver(AutoLuaEngine.Target.ENGINE.value) { state ->
      if (state == AutoLuaEngine.State.RUNNING) {
        hasReachedRunning = true
      }
    }
    com.autolua.engine.core.root.Client.setUnexpectedDisconnectListener {
      handleUnexpectedDisconnect()
    }
  }

  fun setAutoRestartEnabled(enabled: Boolean) {
    autoRestartEnabled = enabled
  }

  private fun handleUnexpectedDisconnect() {
    customScope.launch {
      val prev = engine
      if (prev != null) {
        runCatching { prev.removeObserver(listener) }
        engine = null
      }
      lastStartFailed = false
      if (!autoRestartEnabled || intentionallyStopped || !hasReachedRunning) {
        return@launch
      }
      val now = System.currentTimeMillis()
      while (recentRestartTimestamps.isNotEmpty() && now - recentRestartTimestamps.first() > RESTART_WINDOW_MS) {
        recentRestartTimestamps.removeFirst()
      }
      if (recentRestartTimestamps.size >= MAX_RESTARTS_PER_WINDOW) {
        Log.e(TAG, "Engine crashed $MAX_RESTARTS_PER_WINDOW times within ${RESTART_WINDOW_MS / 1000}s; pausing auto-restart")
        errorListener?.invoke(IllegalStateException("引擎子进程连续异常退出，已暂停自动重启，请点击重试或检查 Root 权限"))
        return@launch
      }
      val attempt = recentRestartTimestamps.size
      recentRestartTimestamps.addLast(now)
      val delayMs = 1000L shl attempt // 1s, 2s, 4s
      Log.w(TAG, "Root engine process exited unexpectedly; scheduling auto-restart #${attempt + 1} in ${delayMs}ms")
      pendingRestartJob?.cancel()
      pendingRestartJob = customScope.launch {
        delay(delayMs)
        if (intentionallyStopped || engine != null) return@launch
        val eng = tryEnsureEngine(allowCreateAfterFailure = true) ?: return@launch
        if (eng.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.IDLE) {
          eng.start(null)
        }
      }
    }
  }

  fun setErrorListener(listener: (Throwable) -> Unit) {
    errorListener = listener
  }

  fun setScriptLogListener(listener: ((level: Int, source: String, line: Int, message: String) -> Unit)?) {
    AutoLuaEngineOnLocal.setScriptLogListener(listener)
    com.autolua.engine.core.root.Client.setScriptLogListener(listener)
  }

  override fun setRootDir(rootDir: String) {
    lastRootDir = rootDir
    customScope.launch {
      engine?.setRootDir(rootDir)
    }
  }

  fun setEntries(initEntry: String, mainEntry: String) {
    initEntryPath = initEntry.trim()
    mainEntryPath = mainEntry.trim().ifEmpty { "src/main.lua" }
  }

  private fun normalizeEntry(entry: String): String {
    val clean = entry.replace('\\', '/').trim().removePrefix("./")
    return if (clean.startsWith("src/")) clean.removePrefix("src/") else clean
  }

  private fun quoteLuaString(s: String): String {
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\""
  }

  fun startTask(){
    customScope.launch {
      val eng = tryEnsureEngine(allowCreateAfterFailure = false) ?: return@launch
      if (eng.getState(AutoLuaEngine.Target.WORKER) != AutoLuaEngine.State.IDLE) {
        return@launch
      }
      lastRootDir?.let { eng.setRootDir(it) }
      val lines = mutableListOf<String>()
      val normInit = normalizeEntry(initEntryPath)
      val normMain = normalizeEntry(mainEntryPath.ifEmpty { "src/main.lua" })
      if (normInit.isNotEmpty() && normInit != normMain) {
        val initExists = lastRootDir?.let { root ->
          java.io.File(root, "src/$normInit").isFile || java.io.File(root, normInit).isFile
        } ?: true
        if (initExists) {
          lines.add("local _init = loadfile(${quoteLuaString(normInit)})")
          lines.add("if _init then _init() end")
        }
      }
      lines.add("assert(loadfile(${quoteLuaString(normMain)}))()")
      eng.execute(lines.joinToString("\n"), AutoLuaEngine.FLAG_NEW_LUA)
    }
  }


  fun setEngineCreator(creator:()->AutoLuaEngine){
    engineCreator = creator
  }

  private fun tryEnsureEngine(allowCreateAfterFailure: Boolean = false): AutoLuaEngine? {
    engine?.let { return it }
    if (lastStartFailed && !allowCreateAfterFailure) {
      return null
    }
    return try {
      val created = engineCreator?.invoke() ?: throw IllegalStateException("engine is null")
      created.addObserver(listener)
      lastRootDir?.let { created.setRootDir(it) }
      engine = created
      lastStartFailed = false
      created
    } catch (t: Throwable) {
      Log.e("AutoLuaEngineProxy", "Failed to initialize AutoLuaEngine", t)
      lastStartFailed = true
      errorListener?.invoke(t)
      null
    }
  }



  override fun start(callback: Callback?) {
    intentionallyStopped = false
    pendingRestartJob?.cancel()
    pendingRestartJob = null
    customScope.launch {
      val eng = tryEnsureEngine(allowCreateAfterFailure = true) ?: return@launch
      if (eng.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.IDLE) {
        eng.start(callback)
      }
    }
  }

  override fun stop() {
    intentionallyStopped = true
    pendingRestartJob?.cancel()
    pendingRestartJob = null
    customScope.launch {
      engine?.stop()
    }
  }

  override fun getState(target: AutoLuaEngine.Target): AutoLuaEngine.State {
    return engine?.getState(target) ?: AutoLuaEngine.State.IDLE
  }

  override fun destroy() {
    intentionallyStopped = true
    hasReachedRunning = false
    pendingRestartJob?.cancel()
    pendingRestartJob = null
    customScope.launch {
      engine?.destroy()
      engine = null
      lastStartFailed = false
    }
  }


  override fun execute(script: String, flags: Int): Int {
    customScope.launch {
      tryEnsureEngine()?.execute(script, flags)
    }
    return 0
  }

  override fun execute(script: ByteArray, codeMode: LuaContext.CodeMode, flags: Int): Int {
    customScope.launch {
      tryEnsureEngine()?.execute(script, codeMode, flags)
    }
    return 0
  }

  override fun interrupt() {
    customScope.launch {
      engine?.interrupt()
    }
  }

  override fun pause() {
    customScope.launch {
      engine?.pause()
    }
  }

  override fun resume() {
    customScope.launch {
      engine?.resume()
    }
  }

  override fun startDebugger(debuggerConfigure: AutoLuaEngine.DebuggerConfigure) {
    intentionallyStopped = false
    pendingRestartJob?.cancel()
    pendingRestartJob = null
    customScope.launch {
      val eng = tryEnsureEngine(allowCreateAfterFailure = true) ?: return@launch
      if(eng.getState() == AutoLuaEngine.State.IDLE){
        eng.start()
      }
      eng.startDebugger(debuggerConfigure)
    }
  }

  override fun stopDebugger() {
    customScope.launch {
      engine?.stopDebugger()
    }
  }

}