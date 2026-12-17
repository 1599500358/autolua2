package com.autolua.engine.core.root

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Parcel
import android.os.Parcelable
import android.util.Log
import com.autolua.engine.base.MethodCache
import com.autolua.engine.base.Releasable
import com.autolua.engine.common.Observable
import com.autolua.engine.common.ObservableImpOnMainThread
import com.autolua.engine.common.Observer
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineOnLocal
import com.autolua.engine.core.backend.AdbShellEngineConnector
import com.autolua.engine.common.Utils
import com.autolua.engine.core.composite.CodeProvider
import com.autolua.engine.core.composite.ResourceProvider
import com.autolua.engine.extension.display.Display
import com.autolua.engine.extension.input.InputManager
import com.autolua.engine.extension.node.UiAutomator
import kotlinx.parcelize.Parcelize
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object Client {
  @Parcelize
  data class LocalService(val name:String,val interfaceName:String,
                          val serviceId:UInt? = null,
                          val className:String? = null):Parcelable

  class Builder(context:Context):AutoLuaEngine.Builder{
    private val appPackageName = context.packageName
    private val packagePath = context.packageCodePath
    private var shellCommand = "su"
    private var useLocalSocket = true
    private var cancelOnAdbShell = false
    private var preAcceptedSocket: LocalSocket? = null
    private var unexpectedDisconnectListener: (() -> Unit)? = null
    private val environments = mutableListOf<AutoLuaEngine.Environment<*>>()
    private val localServices = mutableListOf<LocalService>()
    private val remoteServices = mutableListOf<AutoLuaEngine.RemoteServerConfigure>()
    private val serviceManager = ServiceManagerImp()
    private val codeProviders = CodeProvider()
    private val resourceProviders = ResourceProvider()
    private val observer = MyObserver()

    fun setShellCommand(cmd: String): Builder {
      shellCommand = cmd
      return this
    }

    fun setUseLocalSocket(enabled: Boolean): Builder {
      useLocalSocket = enabled
      return this
    }

    fun setCancelOnAdbShell(enabled: Boolean): Builder {
      cancelOnAdbShell = enabled
      return this
    }

    fun attachAcceptedSocket(socket: LocalSocket): Builder {
      preAcceptedSocket = socket
      return this
    }

    fun setOnUnexpectedDisconnect(listener: (() -> Unit)?): Builder {
      unexpectedDisconnectListener = listener
      return this
    }
    init{
      serviceManager.registerService(InvokePackage.CODE_PROVIDER,codeProviders,AutoLuaEngine.CodeProvider::class.java)
      serviceManager.registerService(InvokePackage.RESOURCE_PROVIDER,resourceProviders,AutoLuaEngine.ResourceProvider::class.java)
      serviceManager.registerService(InvokePackage.OBSERVER,observer,Observer::class.java)
    }
    override fun addRemoteService(remoteServerConfigure: AutoLuaEngine.RemoteServerConfigure): AutoLuaEngine.Builder {
      remoteServices.add(remoteServerConfigure)
      return this
    }

    override fun addLocalService(localService: AutoLuaEngine.LocalService<*>): AutoLuaEngine.Builder {
      val obj = if(localService.type == AutoLuaEngine.LocalService.Type.CLASS){
        LocalService(localService.name,localService.mInterface!!.name,className = localService.mClass!!.name)
      }else{
        val serviceId = serviceManager.registerService(localService.service!!,localService.mInterface!!)
        LocalService(localService.name,localService.mInterface!!.name,serviceId = serviceId)
      }
      localServices.add(obj)
      return this
    }

    override fun addLocalService(
      name: String,
      service: Any,
      thisInterface: Class<*>
    ): AutoLuaEngine.Builder {
      val serviceId = serviceManager.registerService(service,thisInterface)
      localServices.add(LocalService(name,thisInterface.name,serviceId = serviceId))
      return this
    }

    override fun addLocalService(
      name: String,
      serviceClass: Class<*>,
      thisInterface: Class<*>
    ): AutoLuaEngine.Builder {
      localServices.add(LocalService(name,thisInterface.name,className = serviceClass.name))
      return this
    }

    override fun addEnvironment(key: String, value: Any): AutoLuaEngine.Builder {
      environments.add(AutoLuaEngine.Environment(key,value))
      return this
    }

    override fun addCodeProvider(codeProvider: AutoLuaEngine.CodeProvider): AutoLuaEngine.Builder {
      codeProviders.addProvider(codeProvider)
      return this
    }

    override fun addResourceProvider(resourceProvider: AutoLuaEngine.ResourceProvider): AutoLuaEngine.Builder {
      resourceProviders.addProvider(resourceProvider)
      return this
    }

    override fun setDisplay(display: Display): AutoLuaEngine.Builder {
      TODO("Not yet implemented")
    }

    override fun setInputManager(inputManager: InputManager): AutoLuaEngine.Builder {
      TODO("Not yet implemented")
    }

    override fun setUiAutomator(uiAutomator: UiAutomator): AutoLuaEngine.Builder {
      TODO("Not yet implemented")
    }

    override fun isRoot(isRoot: Boolean): AutoLuaEngine.Builder {
      TODO("Not yet implemented")
    }


    override fun build():AutoLuaEngine?{
      val existingSock = preAcceptedSocket
      if (existingSock != null) {
        val transporter: Transporter = LocalSocketTransport(existingSock)
        return completeHandshake(null, transporter, drainStderr = false)
      }
      val safePkg = appPackageName.replace(Regex("[^a-zA-Z0-9_.]"), "_")
      val socketName = "autolua2_ipc_${safePkg}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
      var serverSocket: LocalServerSocket? = if (useLocalSocket) {
        runCatching { LocalServerSocket(socketName) }.onFailure {
          Log.w(TAG, "Failed to bind LocalServerSocket ($socketName), falling back to stdio: ${it.message}")
        }.getOrNull()
      } else null

      val starter = RootProcessStarter()
        .setShellCommand(shellCommand)
        .setPackagePath(packagePath)
        .setStartClass(Server::class.java)
      if (serverSocket != null) {
        starter.setArgs(listOf("--socket=$socketName"))
      }
      val process = starter.start()
      if (process == null) {
        runCatching { serverSocket?.close() }
        return null
      }

      val stdioTransporter = TransportImp(process.errorStream, process.outputStream)
      stdioTransporter.setOnOtherMessage { log(it) }
      var activeTransporter: Transporter = stdioTransporter
      var drainStderr = false

      val srvSock = serverSocket
      if (srvSock != null) {
        val cancelRoot = {
          Log.i(TAG, "Cancelling pending root engine startup because ADB shell socket arrived")
          runCatching { srvSock.close() }
          runCatching { process.destroy() }
          Unit
        }
        val removeListener = if (cancelOnAdbShell) {
          val unsub = AdbShellEngineConnector.addOnSocketAcceptedListener(Runnable { cancelRoot() })
          if (AdbShellEngineConnector.hasPendingSocket()) {
            cancelRoot()
          }
          unsub
        } else null
        val hello = try {
          stdioTransporter.rawRead()?.toString(Charsets.UTF_8)
        } finally {
          removeListener?.invoke()
        }
        if (hello == null) {
          runCatching { srvSock.close() }
          runCatching { process.destroy() }
          return null
        }
        if (hello == "uds_ok") {
          val accepted = try {
            srvSock.accept()
          } catch (t: Throwable) {
            Log.e(TAG, "LocalServerSocket accept failed after uds_ok", t)
            runCatching { srvSock.close() }
            runCatching { process.destroy() }
            return null
          }
          runCatching { srvSock.close() }
          activeTransporter = LocalSocketTransport(accepted)
          drainStderr = true
          Log.i(TAG, "Connected root engine over LocalSocket UDS (@$socketName)")
        } else {
          Log.w(TAG, "Server requested stdio IPC fallback (hello=$hello)")
          runCatching { srvSock.close() }
        }
      }

      return completeHandshake(process, activeTransporter, drainStderr)
    }

    private fun completeHandshake(process: Process?, transporter: Transporter, drainStderr: Boolean): AutoLuaEngine? {
      val parcel = Parcel.obtain()
      parcel.writeValue(environments)
      parcel.writeValue(localServices)
      parcel.writeValue(remoteServices)
      val data = parcel.marshall()
      parcel.recycle()
      try {
        transporter.rawWrite(data)
      } catch (t: Throwable) {
        Log.e(TAG, "Failed to write engine init parcel", t)
        runCatching { transporter.stop() }
        runCatching { process?.destroy() }
        return null
      }
      val result = transporter.rawRead()
      if (result == null || result.toString(Charsets.UTF_8) != "ok") {
        runCatching { transporter.stop() }
        runCatching { process?.destroy() }
        return null
      }
      return Proxy.newProxyInstance(AutoLuaEngine::class.java.classLoader,
        arrayOf(AutoLuaEngine::class.java),
        ClientInvocationHandler(process, transporter, serviceManager, observer, drainStderr, unexpectedDisconnectListener)
      ) as AutoLuaEngine
    }
  }

  private class MyObserver:Observer<AutoLuaEngine.State>{
    val observers = ObservableImpOnMainThread<AutoLuaEngine.State>()
    @Volatile
    var state = AutoLuaEngine.State.IDLE
    @Volatile
    var debugState = AutoLuaEngine.State.IDLE
    @Volatile
    var workerState = AutoLuaEngine.State.IDLE

    private fun changeAndNotifyState(newState:AutoLuaEngine.State,target:AutoLuaEngine.Target){
      Log.d(TAG,"$target Change state to $newState")
      when(target){
        AutoLuaEngine.Target.ENGINE -> {
          if(state == newState) return
          state = newState
        }
        AutoLuaEngine.Target.WORKER ->{
          if(workerState == newState) return
          workerState = newState
        }
        AutoLuaEngine.Target.DEBUGGER ->{
          if(debugState == newState) return
          debugState = newState
        }
      }
      if(target == AutoLuaEngine.Target.WORKER && newState == AutoLuaEngine.State.IDLE){
        Log.d(TAG,"Release worker service")
      }
      observers.notifyObservers(newState,target.value)
    }

    override fun onUpdate(data: AutoLuaEngine.State, flags: Int) {
      changeAndNotifyState(data,AutoLuaEngine.Target.fromInt(flags))
    }
  }

  private class ClientInvocationHandler(private val process:Process?,
                                        private val transporter: Transporter,
                                        private val serviceManager: ServiceManager,
    private val observer:MyObserver,
    private val drainStderr: Boolean,
    private val onUnexpectedDisconnect: (() -> Unit)?) : InvocationHandler {
    private val dataCallbackManager = DataCallbackManager<Parcel>()
    private val proxyMethods = mutableMapOf<String,(Array<out Any>?)->Any?>()
    private val releasableName:String
    private val destroying = AtomicBoolean(false)
    private val disconnectFired = AtomicBoolean(false)
    private val exitLatch = CountDownLatch(1)
    private val stdOut: Thread? = process?.let { proc ->
      Thread({
        try{
          val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
          while(true){
            val line = reader.readLine() ?: break
            log(line)
          }
        }catch (_:Exception){
          if (!destroying.get()) {
            Log.d(TAG,"read stdout ended")
          }
        }
      }, "AutoLua-Root-Stdout").apply { isDaemon = true }
    }
    private val stdErr: Thread? = if (drainStderr && process != null) {
      Thread({
        try {
          val reader = BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8))
          while (true) {
            val line = reader.readLine() ?: break
            log(line)
          }
        } catch (_: Exception) {
          // ignore on shutdown
        }
      }, "AutoLua-Root-Stderr").apply { isDaemon = true }
    } else null
    private val lastLastingIds = serviceManager.allIds().toSet()

    init {
      transporter.setOnMessage {
        if (it.size == EXIT_BYTES.size && it.contentEquals(EXIT_BYTES)) {
          exitLatch.countDown()
          return@setOnMessage
        }
        val parcel = Parcel.obtain()
        try{
          parcel.unmarshall(it,0,it.size)
          parcel.setDataPosition(0)
          val type = parcel.readByte().toInt()
          Log.d(TAG,"receive type $type")
          if(type == 1){
            onHandlerRequest(parcel)
          }else{
            dataCallbackManager.notify(parcel.readInt(),parcel)
          }
        }finally {
          parcel.recycle()
        }
      }
      transporter.setOnClose {
        exitLatch.countDown()
        if (!destroying.get() && disconnectFired.compareAndSet(false, true)) {
          Log.w(TAG, "Privileged engine IPC closed unexpectedly (EOF)")
          dataCallbackManager.clear()
          // Notify ENGINE IDLE first so DebugServiceImp can detect an unexpected crash while RUNNING.
          observer.onUpdate(AutoLuaEngine.State.IDLE, AutoLuaEngine.Target.ENGINE.value)
          observer.onUpdate(AutoLuaEngine.State.IDLE, AutoLuaEngine.Target.DEBUGGER.value)
          observer.onUpdate(AutoLuaEngine.State.IDLE, AutoLuaEngine.Target.WORKER.value)
          onUnexpectedDisconnect?.invoke()
          globalUnexpectedDisconnectListener?.invoke()
        }
      }
      onInitProxyMethod()
      transporter.start()
      stdOut?.start()
      stdErr?.start()
      releasableName = Releasable::class.java.methods[0].name
    }

    private fun onInitProxyMethod() {
      proxyMethods["getState"]= {
        val target = it?.get(0) as AutoLuaEngine.Target
        when(target) {
          AutoLuaEngine.Target.ENGINE -> observer.state
          AutoLuaEngine.Target.WORKER -> observer.workerState
          AutoLuaEngine.Target.DEBUGGER -> observer.debugState
        }
      }
    }
    private val methodCache = MethodCache()
    private fun findMethod(servicePage: ServiceManager.ServicePage, method: String, args: Array<out Any>?): Method {
      val clazz = servicePage.interfaceClass
      val argCount = args?.size ?: 0
      val candidates = clazz.methods.filter { it.name == method && it.parameterTypes.size == argCount }
      if (candidates.size == 1) {
        return candidates[0]
      }
      if (candidates.size > 1 && args != null) {
        val exact = candidates.firstOrNull { m ->
          m.parameterTypes.indices.all { i ->
            val arg = args[i] ?: return@all true
            val pt = m.parameterTypes[i]
            pt.isInstance(arg) ||
              (pt == Int::class.javaPrimitiveType && arg is Int) ||
              (pt == Long::class.javaPrimitiveType && arg is Long) ||
              (pt == Boolean::class.javaPrimitiveType && arg is Boolean) ||
              (pt == Double::class.javaPrimitiveType && arg is Double) ||
              (pt == Float::class.javaPrimitiveType && arg is Float)
          }
        }
        if (exact != null) return exact
      }
      return methodCache.findMethod(clazz,method) ?: throw NoSuchMethodException("Method not found: $method")
    }


    private fun onHandlerRequest(parcel: Parcel){
      val invokePackage = parcel.readValue(InvokePackage::class.java.classLoader) as InvokePackage?
        ?: return
      val serviceId = invokePackage.serviceId
      val callId = invokePackage.callId
      val methodName = invokePackage.method
      Log.d(TAG,"service $serviceId invoke method $methodName")
      val args = invokePackage.args
      val response = Parcel.obtain()
      response.writeByte(2)
      response.writeInt(callId)
      try{
        val service = serviceManager.findService(serviceId) ?: throw IllegalArgumentException("Service not found")
        var result: Any?
        if(methodName == releasableName && args == null){
          if(!lastLastingIds.contains(serviceId)){
            serviceManager.unregisterService(serviceId)
          }
          result = if(Releasable::class.java.isAssignableFrom(service.interfaceClass)){
            service.interfaceClass.getMethod(releasableName).invoke(service.instance)
          }else{
            null
          }
        }else{
          val method = findMethod(service,methodName,args)
          result = if(args == null) method.invoke(service.instance) else method.invoke(service.instance,*args)
          if(method.returnType.isInterface){
            result = serviceManager.registerService(result,method.returnType).toLong()
          }
        }
        response.writeNoException()
        response.writeValue(result)
      }catch (e:Exception){
        e.printStackTrace()
        response.writeException(e)
      }
      Utils.log(TAG,"data size ${response.dataSize()}  data position ${response.dataPosition()}")
      val data = response.marshall()
      transporter.send(data)
      response.recycle()
    }
    private fun hasMethod(clazz: Class<*>, method: Method):Boolean{
      return try{
        clazz.getMethod(method.name,*method.parameterTypes)
        true
      }catch (e:NoSuchMethodException){
        false
      }
    }

    override fun invoke(proxy: Any, method: Method, args: Array<out Any>?): Any? {
      if(hasMethod(Observable::class.java,method)){
        return if(args == null) method.invoke(observer.observers) else method.invoke(observer.observers,*args)
      }
      val proxyMethod = proxyMethods[method.name]
      if(proxyMethod != null){
        return proxyMethod(args)
      }
      if (method.name == "destroy") {
        destroying.set(true)
      }
      val parcel = Parcel.obtain()
      parcel.writeByte(1)
      val invokePackage = InvokePackage(0u, 0, method.name, args)
      parcel.writeValue(invokePackage)
      val data = parcel.marshall()
      parcel.recycle()
      transporter.send(data)
      if(method.name == "destroy"){
        return onDestroy()
      }
      return when (method.returnType) {
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Boolean::class.javaPrimitiveType -> false
        Double::class.javaPrimitiveType -> 0.0
        Float::class.javaPrimitiveType -> 0f
        else -> null
      }
    }


    private fun onDestroy(){
      destroying.set(true)
      try {
        exitLatch.await(3000, TimeUnit.MILLISECONDS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
      }
      stdOut?.interrupt()
      stdErr?.interrupt()
      runCatching { transporter.stop() }
      runCatching { process?.destroy() }
      dataCallbackManager.clear()
      serviceManager.clear()
    }
  }
  private val EXIT_BYTES = "exit".toByteArray(Charsets.UTF_8)
  private const val TAG = "AutoLuaEngineClient"
  private const val DEBUG_LOG_HEADER = "debug:"
  private const val INFO_LOG_HEADER = "info:"
  private const val WARN_LOG_HEADER = "warn:"
  private const val ERROR_LOG_HEADER = "error:"
  @Volatile
  private var scriptLogListener: ((level: Int, source: String, line: Int, message: String) -> Unit)? = null
  @Volatile
  private var globalUnexpectedDisconnectListener: (() -> Unit)? = null

  fun setUnexpectedDisconnectListener(listener: (() -> Unit)?) {
    globalUnexpectedDisconnectListener = listener
  }

  fun setScriptLogListener(listener: ((level: Int, source: String, line: Int, message: String) -> Unit)?) {
    scriptLogListener = listener
  }

  private fun log(message:String){
    if (message.startsWith(AutoLuaEngineOnLocal.SCRIPT_LOG_PREFIX)) {
      try {
        val obj = org.json.JSONObject(message.substring(AutoLuaEngineOnLocal.SCRIPT_LOG_PREFIX.length))
        val level = obj.optInt("lv", 1)
        val source = obj.optString("s", "")
        val line = obj.optInt("ln", 0)
        val text = obj.optString("m", "")
        when (level) {
          0 -> Log.d("AutoLuaScript", "[$source:$line] $text")
          2 -> Log.w("AutoLuaScript", "[$source:$line] $text")
          3 -> Log.e("AutoLuaScript", "[$source:$line] $text")
          else -> Log.i("AutoLuaScript", "[$source:$line] $text")
        }
        scriptLogListener?.invoke(level, source, line, text)
      } catch (e: Throwable) {
        Log.w(TAG, "Failed to parse script log line", e)
      }
      return
    }
    when {
      message.startsWith(DEBUG_LOG_HEADER) -> {
        val log = message.substring(DEBUG_LOG_HEADER.length)
        Log.d(TAG, log)
      }
      message.startsWith(INFO_LOG_HEADER) -> {
        val log = message.substring(INFO_LOG_HEADER.length)
        Log.i(TAG,log)
      }
      message.startsWith(WARN_LOG_HEADER) -> {
        val log = message.substring(WARN_LOG_HEADER.length)
        Log.w(TAG,log)
      }
      message.startsWith(ERROR_LOG_HEADER) -> {
        val log = message.substring(ERROR_LOG_HEADER.length)
        Log.e(TAG,log)
      }
      else ->{
        Log.d(TAG,message)
      }
    }
  }
  private fun log(message:ByteArray){
    log(message.toString(Charsets.UTF_8))
  }

}