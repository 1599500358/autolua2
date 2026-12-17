package com.autolua.engine.core.root

import android.annotation.SuppressLint
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Parcel
import android.os.Parcelable
import com.autolua.engine.base.MethodCache
import com.autolua.engine.base.Releasable
import com.autolua.engine.common.Observer
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineOnLocal
import com.autolua.engine.common.Utils
import com.autolua.engine.extension.display.DisplayImplement
import com.autolua.engine.extension.input.InputManagerImp
import com.autolua.engine.extension.node.imp.root.UiAutomatorImp
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess


class Server(private val transporter: Transporter) {
  private lateinit var engine: AutoLuaEngine
  private val observer:Observer<AutoLuaEngine.State> = newService(InvokePackage.OBSERVER)
  private val codeProvider: AutoLuaEngine.CodeProvider = newService(InvokePackage.CODE_PROVIDER)
  private val resourceProvider: AutoLuaEngine.ResourceProvider = newService(InvokePackage.RESOURCE_PROVIDER)
  private val latch = CountDownLatch(1)
  @Volatile private var closing = false
  private val methodCache = MethodCache()
  private val uiAutomator = UiAutomatorImp()

  fun run(){
    transporter.start()
    latch.await()
    onDestroy()
  }

  private fun onDestroy(){
    closing = true
    dataCallbackManager.clear()
    Thread({
      try { Thread.sleep(2500L) } catch (_: InterruptedException) {}
      Runtime.getRuntime().halt(0)
    }, "AutoLua-ServerExitGuard").apply { isDaemon = true; start() }
    if (::engine.isInitialized) {
      runCatching { engine.stop() }
      runCatching { engine.destroy() }
    }
    runCatching { uiAutomator.destroy() }
    runCatching { transporter.rawWrite("exit".toByteArray(Charsets.UTF_8)) }
    runCatching { transporter.stop() }
  }

  private fun findMethod(name:String,args: Array<out Any>?):Method{
    val clazz = AutoLuaEngine::class.java
    val argCount = args?.size ?: 0
    val candidates = clazz.methods.filter { it.name == name && it.parameterTypes.size == argCount }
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
    return methodCache.findMethod(clazz,name) ?: throw NoSuchMethodException(name)
  }

  private fun onHandlerRequest(parcel: Parcel){
    val invokePackage: InvokePackage = parcel.readValue(InvokePackage::class.java.classLoader) as InvokePackage?
      ?: return
    val callId = invokePackage.callId
    val methodName = invokePackage.method
    println("root AutoLuaEngine invoke $methodName")
    val args = invokePackage.args
    val response = Parcel.obtain()
    response.writeByte(2)
    response.writeInt(callId)
    try{
      if(methodName == "destroy"){
        latch.countDown()
        dataCallbackManager.clear()
        response.writeNoException()
        response.writeValue(null)
      }else if(methodName == "interrupt"){
        engine.interrupt()
        dataCallbackManager.cancelInterruptible()
        response.writeNoException()
        response.writeValue(null)
      }else{
        val method = findMethod(methodName,args)
        val result = method.invoke(engine, *args ?: emptyArray())
        response.writeNoException()
        response.writeValue(result)
      }
    }catch (e:Exception){
      if(e is Parcelable){
        response.writeException(e)
      }else{
        response.writeException(RuntimeException(e))
      }
    }
    val data = response.marshall()
    response.recycle()
    transporter.send(data)
  }

  private fun initTransporter(){
    transporter.setOnClose {
      closing = true
      dataCallbackManager.clear()
      latch.countDown()
    }
    transporter.setOnMessage {
      val parcel = Parcel.obtain()
      parcel.unmarshall(it,0,it.size)
      parcel.setDataPosition(0)
      val type = parcel.readByte().toInt()
      Utils.log("server","receive type $type data size ${it.size}")
      if(type == 1){
        try{
          onHandlerRequest(parcel)
        }finally{
          parcel.recycle()
        }
      }else{
        val id = parcel.readInt()
        if (!dataCallbackManager.notify(id, parcel)) {
          parcel.recycle()
        }
      }
    }
  }
  private fun serviceInfo2LocalService(info: Client.LocalService):AutoLuaEngine.LocalService<*>{
    val interfaceClass = Class.forName(info.interfaceName)
    return if(info.serviceId!=null){
      val obj = newService(info.serviceId,interfaceClass)
      AutoLuaEngine.LocalService(info.name,obj,interfaceClass)
    }
    else{
      val r= AutoLuaEngine.LocalService<Any>(info.name, AutoLuaEngine.LocalService.Type.CLASS)
      r.mClass = Class.forName(info.className!!) as Class<Any>
      r.mInterface = interfaceClass
      r
    }
  }

  @SuppressLint("Recycle")
  private fun initEngine():Boolean{
    val data = transporter.rawRead()
    if(data == null || data.isEmpty()){
      exitProcess(1)
    }
    val parcel = Parcel.obtain()
    parcel.unmarshall(data,0,data.size)
    parcel.setDataPosition(0)
    val environments = parcel.readValue(AutoLuaEngine.Environment::class.java.classLoader) as List<AutoLuaEngine.Environment<*>>
    val localServices = parcel.readValue(Client.LocalService::class.java.classLoader) as List<Client.LocalService>
    val remoteServices = parcel.readValue(AutoLuaEngine.RemoteServerConfigure::class.java.classLoader) as List<AutoLuaEngine.RemoteServerConfigure>
    val builder = AutoLuaEngineOnLocal.Builder()
    for(env in environments){
      builder.addEnvironment(env.key,env.value)
    }
    for(info in localServices){
      builder.addLocalService(serviceInfo2LocalService(info))
    }
    for(info in remoteServices){
      builder.addRemoteService(info)
    }
    builder.addCodeProvider(codeProvider)
    builder.addResourceProvider(resourceProvider)
    builder.setDisplay(DisplayImplement())
    builder.setInputManager(InputManagerImp.instance)
    builder.setUiAutomator(uiAutomator)
    builder.isRoot(true)
    engine = builder.build()
    AutoLuaEngineOnLocal.changeLogChannel(1)
    engine.addObserver(observer)
    return true
  }

  fun init():Boolean{
    initTransporter()
    if(initEngine()){
      transporter.rawWrite("ok".toByteArray())
      return true
    }else{
      transporter.rawWrite("abort".toByteArray())
    }
    return false
  }

  companion object{
    private fun connectTransport(args: Array<String>): Transporter {
      val socketName = args.firstOrNull { it.startsWith("--socket=") }
        ?.removePrefix("--socket=")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
      val socketOnly = args.contains("--socket-only")
      if (socketName != null) {
        val maxAttempts = if (socketOnly) 25 else 1
        var lastErr: Throwable? = null
        for (attempt in 1..maxAttempts) {
          try {
            val sock = LocalSocket()
            sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            if (!socketOnly) {
              TransportImp(System.`in`, System.err, true).rawWrite("uds_ok".toByteArray(Charsets.UTF_8))
            }
            return LocalSocketTransport(sock)
          } catch (t: Throwable) {
            lastErr = t
            if (attempt < maxAttempts) {
              Thread.sleep(200)
            }
          }
        }
        val t = lastErr ?: IllegalStateException("LocalSocket connect failed")
        println("LocalSocket IPC connect failed ($socketName): ${t.message}; socketOnly=$socketOnly")
        if (socketOnly) {
          throw t
        }
        val fallback = TransportImp(System.`in`, System.err, true)
        fallback.rawWrite("uds_fail".toByteArray(Charsets.UTF_8))
        return fallback
      }
      return TransportImp(System.`in`, System.err, true)
    }

    @JvmStatic
    fun main(args: Array<String>){
      Utils.inRootProcess = true
      val transport = try {
        connectTransport(args)
      } catch (t: Throwable) {
        t.printStackTrace(System.err)
        exitProcess(2)
      }
      val server = Server(transport)
      if(!server.init()){
        exitProcess(1)
      }else{
        Utils.log("Server","start")
        server.run()
        exitProcess(0)
      }
    }
  }

  private fun newService(serviceId:UInt,serviceInterface:Class<*>):Any{
    val interfaces = if(!serviceInterface.isAssignableFrom(Releasable::class.java)) arrayOf(serviceInterface,Releasable::class.java) else arrayOf(serviceInterface)
    return Proxy.newProxyInstance(serviceInterface.classLoader, interfaces,ServiceInvocationHandler(serviceId))
  }

  private inline fun <reified T : Any> newService(serviceId:UInt): T {
    return newService(serviceId,T::class.java) as T
  }

  private fun invoke(serviceId:UInt, method:Method, args:Array<out Any>?):Any?{
    val interruptible = serviceId != InvokePackage.OBSERVER && method.declaringClass != Releasable::class.java
    if (closing) {
      if (interruptible) {
        throw RuntimeException("interrupt")
      }
      return null
    }
    val callId = dataCallbackManager.create(interruptible)
    val response = try {
      val parcel = Parcel.obtain()
      val data = try {
        val invokePackage = InvokePackage(serviceId,callId,method.name,args)
        parcel.writeByte(1)
        parcel.writeValue(invokePackage)
        parcel.marshall()
      } finally {
        parcel.recycle()
      }
      transporter.send(data)
      dataCallbackManager.waitAndRemote(callId, 0)
    } catch (e: Throwable) {
      dataCallbackManager.remove(callId)
      throw e
    }
    if (response == null) {
      if (interruptible) {
        throw RuntimeException("interrupt")
      }
      return null
    }
    try{
      Utils.log("server","invoke wait response ${response.dataSize()}  ${response.dataPosition()}")
      response.readException()
      if(method.returnType.isInterface){
        val result = response.readValue(Long::class.java.classLoader) as Long?
        Utils.log("server","invoke result $result")
        return if(result!=null && result >0){
          newService(result.toUInt(),method.returnType)
        }else
          null
      }
      val result = response.readValue(method.returnType.classLoader)
      return result
    }finally {
      response.recycle()
    }

  }

  private val dataCallbackManager = DataCallbackManager<Parcel>()

  inner class ServiceInvocationHandler(private val serviceId:UInt): InvocationHandler {
    override fun invoke(proxy: Any?, method: Method, args: Array<out Any>?): Any? {
      Utils.log("server","invoke ${method.name}")
      return this@Server.invoke(serviceId,method,args)
    }
  }
}