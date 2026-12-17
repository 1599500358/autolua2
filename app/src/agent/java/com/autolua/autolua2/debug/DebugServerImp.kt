package com.autolua.autolua2.debug

import android.util.Log
import com.autolua.engine.core.root.DataCallbackManager
import com.autolua.engine.common.Observable
import com.autolua.engine.common.ObservableImp
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufUtil
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.EventLoopGroup
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.codec.ByteToMessageDecoder
import io.netty.handler.codec.LengthFieldBasedFrameDecoder
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpObjectAggregator
import java.net.InetSocketAddress
import io.netty.handler.codec.http.*
import io.netty.util.AttributeKey
import java.util.concurrent.atomic.AtomicReference
import com.autolua.autolua2.BuildConfig
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.engine.proto.Authorization
import com.autolua.engine.proto.Interaction
import com.autolua.autolua2.protobuf.RequestResource
import com.autolua.autolua2.protobuf.RequestResource.GetResourceRequest
import com.immomo.luanative.hotreload.HotReloadServer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean


class DebugServerImp(private var group: EventLoopGroup ): DebugServer,
  Observable<DebugServer.State> by ObservableImp<DebugServer.State>() {
  companion object{
    private const val TAG = "DebugServerImp"
    private const val HEADER_SIZE = 5
    private const val MIN_HEADER_SIZE = HEADER_SIZE
    private const val MAX_FRAME_SIZE = 1024 * 1024 * 16
    private const val EXECUTE_CODE_TYPE = 1
    private const val INTERRUPT_TYPE = 2
    private const val AUTH_MESSAGE_REQUEST = 100
    private const val AUTH_MESSAGE_RESPONSE = 101
    private const val GET_RESOURCE_REQUEST = 102
    private const val GET_RESOURCE_RESPONSE = 103
    private const val AUTH_MESSAGE_MAX_SIZE = 1024
    private const val PROTOCOL_VERSION = 2
    private val MY_TYPE_KEY = AttributeKey.newInstance<SessionType>("sessionType")
  }

  private var auth:String = ""
  @Volatile
  private var listenPort: Int = 0

  private var handleUIDebugKitMessage: ((type:Int, data:ByteArray) -> Unit)? = null

  @Volatile
  private var kitAutoLuaDebugCtx:ChannelHandlerContext? = null
  @Volatile
  private var workerAutoLuaDebugCtx:ChannelHandlerContext? = null
  @Volatile
  private var uiDebugCtx:ChannelHandlerContext? = null
  @Volatile
  private var lastExecuteFrame: ByteArray? = null


  private fun createChannelActiveHandler():ChannelInboundHandlerAdapter{
    return object : ChannelInboundHandlerAdapter(){
      override fun channelActive(ctx: ChannelHandlerContext) {
        val inSocket = ctx.channel().remoteAddress() as InetSocketAddress
        val clientIP = inSocket.address.hostAddress
        val clientPort = inSocket.port
        Log.i("ChannelActiveHandler", "新的连接：$clientIP : $clientPort")
      }
      override fun channelInactive(ctx: ChannelHandlerContext) {
        val inSocket = ctx.channel().remoteAddress() as InetSocketAddress
        val clientIP = inSocket.address.hostAddress
        val clientPort = inSocket.port
        Log.i("ChannelActiveHandler", "连接断开：$clientIP : $clientPort")
        val type = ctx.channel().attr(MY_TYPE_KEY).get() ?: return
        when(type){
          SessionType.UNKNOWN -> {}
          SessionType.HTTP -> {}
          SessionType.KIT_AUTO_LUA_DEBUG -> {
            if (kitAutoLuaDebugCtx === ctx) {
              kitAutoLuaDebugCtx = null
              lastExecuteFrame = null
              dataCallbackManager.clear()
              kitDebugConnectionListener?.invoke(false)
            }
          }
          SessionType.UI_DEBUG -> {
            if (uiDebugCtx === ctx) {
              uiDebugCtx = null
              uiDebugKitListener?.invoke(false)
            }
          }
          SessionType.WORKER_AUTO_LUA_DEBUG -> {
            if (workerAutoLuaDebugCtx === ctx) {
              workerAutoLuaDebugCtx = null
            }
          }
        }
      }
    }
  }


  private enum class SessionType{
    UNKNOWN,
    HTTP,
    KIT_AUTO_LUA_DEBUG,
    UI_DEBUG,
    WORKER_AUTO_LUA_DEBUG
  }

  private fun compareString(bytes:ByteArray, str:String):Boolean{
    for(i in str.indices){
      if(bytes[i] != str[i].code.toByte())return false
    }
    return true
  }

  private fun isHttpSession(`in`:ByteBuf):Boolean{
    `in`.markReaderIndex()
    val bytes = ByteArray(5)
    `in`.readBytes(bytes)
    try{
      return compareString(bytes,"GET /") || compareString(bytes,"POST ")
    }finally {
      `in`.resetReaderIndex()
    }
  }


  private fun createLengthDecoder():ByteToMessageDecoder{
    return LengthFieldBasedFrameDecoder(MAX_FRAME_SIZE,
      0,
      4,
      -4,
      4)
  }

  private fun createKitAutoLuaDebugHandler():ChannelInboundHandlerAdapter{
    return object : ChannelInboundHandlerAdapter(){
      override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        val buf = msg as ByteBuf
        Log.d(TAG,"receive message from kit auto lua debug size:${buf.readableBytes()}")
        if (buf.readableBytes() < HEADER_SIZE) {
          buf.release()
          return
        }
        buf.markReaderIndex()
        val size = buf.readInt()
        val type = buf.readByte().toInt()
        Log.d(TAG,"type:$type size:$size")
        if(type == GET_RESOURCE_RESPONSE) {
          try {
            onGetResourceResponse(buf)
          } finally {
            buf.release()
          }
        }else{
          val worker = workerAutoLuaDebugCtx
          var notifyScriptStart = false
          if (type == EXECUTE_CODE_TYPE) { // InteractionType.kExecuteCode
            val port = listenPort
            if (port > 0) {
              Configure.setRemote("http://127.0.0.1:$port/")
            }
            if (worker != null && worker.channel().isActive) {
              notifyScriptStart = cacheExecuteFrame(buf)
              if (notifyScriptStart) {
                UserInterfaceImp.instance.clearManualStartFromUi()
              }
            }
          } else if (type == INTERRUPT_TYPE) { // InteractionType.kInterrupt
            UserInterfaceImp.instance.cancelAllProjectUiWaits()
          }
          buf.resetReaderIndex()
          if (worker != null) {
            worker.writeAndFlush(buf)
            if (notifyScriptStart) {
              remoteScriptStartListener?.invoke()
            }
          } else {
            buf.release()
          }
        }
      }
    }
  }

  private fun createWorkerAutoLuaDebugHandler():ChannelInboundHandlerAdapter{
    return object : ChannelInboundHandlerAdapter(){
      override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        val buf = msg as ByteBuf
        Log.d(TAG,"receive message from worker auto lua debug size:${buf.readableBytes()}")
        if (buf.readableBytes() > 0) {
          val kit = kitAutoLuaDebugCtx
          if (kit != null) {
            kit.writeAndFlush(buf)
          } else {
            buf.release()
          }
        } else {
          buf.release()
        }
      }
    }
  }

  private fun onGetResourceResponse( msg: ByteBuf){
    val data = RequestResource.GetResourceResponse.parseFrom(ByteBufUtil.getBytes(msg))
    dataCallbackManager.notify(data.id,data.data.toByteArray())
  }

  private fun createUIDebugHandler():ChannelInboundHandlerAdapter{
    return object : ChannelInboundHandlerAdapter(){
      override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        if(msg is ByteBuf){
          msg.markReaderIndex()
          val type = msg.readByte().toInt()
          if(type == GET_RESOURCE_RESPONSE) {
            onGetResourceResponse(msg)
          }else{
            msg.resetReaderIndex()
            sendMessageToUIDebugWorker(msg)
          }
        }
      }
    }
  }


  private fun createHttpHandler():SimpleChannelInboundHandler<FullHttpRequest>{
    return object : SimpleChannelInboundHandler<FullHttpRequest>(){
      override fun channelRead0(ctx: ChannelHandlerContext, msg: FullHttpRequest) {

        Log.d(TAG,"on request uri:${msg.uri()}")
        val method = msg.method()

        if(method.name() == "GET"){
          val remoteAddr = (ctx.channel().remoteAddress() as? InetSocketAddress)?.address
          val isLoopback = remoteAddr != null && remoteAddr.isLoopbackAddress
          if (!isLoopback && auth.isNotEmpty() && auth != msg.headers().get("Authorization")) {
            val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.UNAUTHORIZED)
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8")
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0)
            ctx.writeAndFlush(response)
            return
          }
          val uri = msg.uri()
          if (uri.contains("..") || uri.contains('\\')) {
            val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST)
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0)
            ctx.writeAndFlush(response)
            return
          }
          val path:String
          val type:RequestResource.ResourceType
          if(uri.startsWith("/ui/")){
            path = uri.substring(4)
            type = RequestResource.ResourceType.UI_CODE
          }else if(uri.startsWith("/res/")){
            path = uri.substring(5)
            type = RequestResource.ResourceType.RESOURCE
          }else{
            path = uri.substring(1)
            type = RequestResource.ResourceType.UNKNOWN
          }
          Log.d(TAG,"on request resource path:$path")
          val responded = AtomicBoolean(false)
          fun sendHttpResult(id: Int, data: ByteArray?) {
            if (!responded.compareAndSet(false, true)) return
            if (id > 0) dataCallbackManager.remove(id)
            if (!ctx.channel().isActive) return
            Log.d(TAG,"response data size:${data?.size}")
            val response:FullHttpResponse
            if (data != null && data.isNotEmpty()) {
              response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK)
              response.content().writeBytes(data)
            } else {
              response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND)
            }
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream")
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes())
            ctx.writeAndFlush(response)
          }
          val reqId = requestUIResource(type, path) { id, data ->
            sendHttpResult(id, data)
          }
          if (reqId > 0) {
            group.schedule({ sendHttpResult(reqId, null) }, 3, TimeUnit.SECONDS)
          }
        }else{
          val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1,HttpResponseStatus.METHOD_NOT_ALLOWED)
          response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream")
          response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes())
          ctx.writeAndFlush(response)
        }
      }
    }
  }

  private fun sendAuthResponse(ctx:ChannelHandlerContext,success:Boolean,message:String = ""): ChannelFuture{
    val response = Authorization.AuthorizationResponse.newBuilder()
      .setCode(if(success) 0 else 1)
      .setMessage(message)
      .setProtocolVersion(PROTOCOL_VERSION)
      .setEngineVersion(BuildConfig.VERSION_NAME)
      .build()
    val bytes = response.toByteArray()
    val buf = ctx.alloc().buffer(HEADER_SIZE + bytes.size)
    buf.writeInt(bytes.size+HEADER_SIZE)
    buf.writeByte(AUTH_MESSAGE_RESPONSE)
    buf.writeBytes(bytes)
    return ctx.writeAndFlush(buf)
  }


  private fun createSocketChooser():ByteToMessageDecoder{
    return object : ByteToMessageDecoder(){
      override fun decode(ctx: ChannelHandlerContext, `in`: ByteBuf, out: MutableList<Any>) {
        Log.i(TAG,"receive new message size = ${`in`.readableBytes()}")
        if(`in`.readableBytes() < MIN_HEADER_SIZE)return
        if(isHttpSession(`in`)){
          Log.d(TAG,"http session")
          ctx.channel().attr(MY_TYPE_KEY).set(SessionType.HTTP)
          ctx.pipeline().remove(this)
          ctx.pipeline().addLast(HttpRequestDecoder())
          ctx.pipeline().addLast(HttpResponseEncoder())
          ctx.pipeline().addLast(HttpObjectAggregator(MAX_FRAME_SIZE))
          ctx.pipeline().addLast(createHttpHandler())
          ctx.pipeline().fireChannelRead(`in`.retain())
          return
        }
        `in`.markReaderIndex()
        val packageSize = `in`.readInt()
        val messageType = `in`.readByte().toUByte()
        Log.i(TAG,"messageType = $messageType size = $packageSize")
        if(messageType != AUTH_MESSAGE_REQUEST.toUByte() || packageSize > AUTH_MESSAGE_MAX_SIZE){
          ctx.close()
          return
        }
        val bodySize = packageSize - HEADER_SIZE
        if(`in`.readableBytes() < bodySize){
          `in`.resetReaderIndex()
          return
        }
        val bytes:ByteArray
        val offset:Int
        if(`in`.hasArray()){
          bytes = `in`.array()
          offset = `in`.arrayOffset() + `in`.readerIndex()
        }else{
          bytes = ByteBufUtil.getBytes(`in`,`in`.readerIndex(),bodySize,false)
          offset = 0
        }

        val authorizationRequest = Authorization.AuthorizationRequest.getDefaultInstance().parserForType.parseFrom(bytes,offset,bodySize)
        if(authorizationRequest.auth != auth){
          Log.d(TAG,"auth failed auth:${authorizationRequest.auth} auth:${auth}")
          sendAuthResponse(ctx, false, "Invalid debug token").addListener(ChannelFutureListener.CLOSE)
          return
        }
        Log.d(TAG,"auth success")
        `in`.skipBytes(packageSize - HEADER_SIZE)
        val type = when(authorizationRequest.sessionType!!){
          Authorization.SessionType.NONE -> SessionType.UNKNOWN
          Authorization.SessionType.KIT_AUTO_LUA_DEBUG -> SessionType.KIT_AUTO_LUA_DEBUG
          Authorization.SessionType.WORKER_AUTO_LUA_DEBUG -> SessionType.WORKER_AUTO_LUA_DEBUG
          Authorization.SessionType.UI_DEBUG -> SessionType.UI_DEBUG
          Authorization.SessionType.UNRECOGNIZED -> SessionType.UNKNOWN
        }
        ctx.pipeline().remove(this)
        ctx.channel().attr(MY_TYPE_KEY).set(type)
        when(type){
          SessionType.UNKNOWN -> {
            ctx.close()
            return
          }
          SessionType.HTTP -> TODO()
          SessionType.KIT_AUTO_LUA_DEBUG -> {
            if (kitAutoLuaDebugCtx !== ctx) {
              lastExecuteFrame = null
            }
            kitAutoLuaDebugCtx = ctx
            ctx.pipeline().addLast(LengthFieldBasedFrameDecoder(MAX_FRAME_SIZE,
              0,
              4,
              -4,
              0)).addLast(createKitAutoLuaDebugHandler())
            sendAuthResponse(ctx,true)
            kitDebugConnectionListener?.invoke(true)
          }
          SessionType.UI_DEBUG -> {
            uiDebugCtx = ctx
            ctx.pipeline().addLast(createLengthDecoder()).addLast(createUIDebugHandler())
            uiDebugKitListener?.invoke(true)
          }
          SessionType.WORKER_AUTO_LUA_DEBUG -> {
            workerAutoLuaDebugCtx = ctx
            // 按完整帧重组后再转发，避免 worker 拆包(5B头+体)与 GET_RESOURCE_REQUEST(102) 交错破坏客户端流
            ctx.pipeline().addLast(LengthFieldBasedFrameDecoder(MAX_FRAME_SIZE,
              0,
              4,
              -4,
              0)).addLast(createWorkerAutoLuaDebugHandler())
            sendAuthResponse(ctx,true)
          }
        }
        ctx.pipeline().fireChannelRead(`in`.retain())
      }
    }
  }

  private fun createMainInitializer():ChannelInitializer<SocketChannel>{
    return object : ChannelInitializer<SocketChannel>(){
      override fun initChannel(ch: SocketChannel) {
        val pipeline = ch.pipeline()
        pipeline.addLast("active",createChannelActiveHandler())
        pipeline.addLast("chooser",createSocketChooser())
      }
    }
  }

  private fun changeState(state: DebugServer.State){
    this.state.set(state)
    notifyObservers(state)
  }


  private val state = AtomicReference(DebugServer.State.IDLE)

  override fun getState(): DebugServer.State {
    return state.get()
  }

  @Volatile
  private var channel:Channel? = null

  private fun startServer(port:Int,callback: (success: Boolean) -> Unit){
    Log.d(TAG,"start server port:$port")
    listenPort = port
    val b = ServerBootstrap()
    b.group(group)
      .channel(NioServerSocketChannel::class.java)
      .childOption(ChannelOption.TCP_NODELAY,true)
      .childOption(ChannelOption.SO_REUSEADDR, true)
      .childOption(ChannelOption.SO_KEEPALIVE,true)
      .childHandler(createMainInitializer())
    val channelFuture = b.bind(port)
    channelFuture.addListener {
      if(it.isSuccess){
        val channel = channelFuture.channel()
        channel.closeFuture().addListener {
          changeState(DebugServer.State.IDLE)
          HotReloadServer.getInstance().setTransporter(null)
        }
        this.channel = channel
        changeState(DebugServer.State.RUNNING)
        callback(true)
      }else{
        changeState(DebugServer.State.IDLE)
        callback(false)
      }
    }
  }


  override fun start(port: Int,auth:String, callback: (success: Boolean) -> Unit) {
    if(state.compareAndSet(DebugServer.State.IDLE,DebugServer.State.STARTING)){
      notifyObservers(DebugServer.State.STARTING)
      this.auth = auth
      startServer(port,callback)
    }else{
      callback(false)
    }
  }

  override fun stop() {
    if(state.compareAndSet(DebugServer.State.RUNNING,DebugServer.State.STOPPING)){
      notifyObservers(DebugServer.State.STOPPING)
      val hadKit = kitAutoLuaDebugCtx != null
      kitAutoLuaDebugCtx = null
      workerAutoLuaDebugCtx = null
      uiDebugCtx = null
      lastExecuteFrame = null
      listenPort = 0
      dataCallbackManager.clear()
      channel?.close()
      if (hadKit) {
        kitDebugConnectionListener?.invoke(false)
      }
    }
  }

  override fun sendMessageToUIDebugKit(type: Int, data: ByteArray) {
    val ctx = uiDebugCtx
    if(ctx == null){
      Log.e(TAG,"uiDebugCtx is null")
      return
    }
    val buf = ctx.alloc().buffer(HEADER_SIZE + data.size)
    buf.writeInt(data.size+HEADER_SIZE)
    buf.writeByte(type)
    if(data.isNotEmpty()){
      buf.writeBytes(data)
    }
    ctx.writeAndFlush(buf)
  }

  override fun setUIDebugKitMessageHandler(handler: (type: Int, data: ByteArray) -> Unit) {
    handleUIDebugKitMessage = handler
  }

  private val dataCallbackManager =
    DataCallbackManager<ByteArray>()

  private fun sendGetRequestRequest(id:Int,type:RequestResource.ResourceType, path:String,ctx:ChannelHandlerContext){
    val request = GetResourceRequest.newBuilder()
    request.type = type
    request.path = path
    request.id = id
    val bytes = request.build().toByteArray()
    val buf = ctx.alloc().buffer(HEADER_SIZE + bytes.size)
    buf.writeInt(bytes.size+HEADER_SIZE)
    buf.writeByte(GET_RESOURCE_REQUEST)
    buf.writeBytes(bytes)
    ctx.writeAndFlush(buf)
  }
  override fun requestUICode(path: String): ByteArray? {
    val ctx = uiDebugCtx?:kitAutoLuaDebugCtx?:return null
    val id = dataCallbackManager.create()
    sendGetRequestRequest(id,RequestResource.ResourceType.UI_CODE,path,ctx)
    return dataCallbackManager.waitAndRemote(id,3000)
  }

  private fun requestUIResource(type:RequestResource.ResourceType,path:String,callback :(id:Int,message:ByteArray?)->Unit):Int {
    val ctx = uiDebugCtx?:kitAutoLuaDebugCtx?:run {
      callback(0, null)
      return 0
    }
    val id = dataCallbackManager.create(callback)
    sendGetRequestRequest(id,type,path,ctx)
    return id
  }


  private fun buildExecuteFrame(payload: ByteArray): ByteArray {
    val frame = ByteArray(HEADER_SIZE + payload.size)
    val total = frame.size
    frame[0] = (total ushr 24).toByte()
    frame[1] = (total ushr 16).toByte()
    frame[2] = (total ushr 8).toByte()
    frame[3] = total.toByte()
    frame[4] = EXECUTE_CODE_TYPE.toByte()
    System.arraycopy(payload, 0, frame, HEADER_SIZE, payload.size)
    return frame
  }

  /**
   * Caches replayable remote ExecuteCode payloads (protocol v2).
   * Skips frames marked `transient = true` and strips `debug_bootstrap` so replaying
   * after a DAP session ends never re-attaches detached breakpoint hooks.
   */
  private fun cacheExecuteFrame(payloadBuf: ByteBuf): Boolean {
    val payloadLen = payloadBuf.readableBytes()
    if (payloadLen <= 0) return false
    val payloadBytes = ByteArray(payloadLen)
    payloadBuf.getBytes(payloadBuf.readerIndex(), payloadBytes)
    val parsed = try {
      Interaction.ExecuteCode.parseFrom(payloadBytes)
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to parse ExecuteCode for replay cache", e)
      return false
    }
    if (parsed.transient || parsed.code.isEmpty) return false
    if (parsed.codeType != Interaction.CodeType.kBinary && parsed.code.toStringUtf8().isBlank()) {
      return false
    }
    val replayPayload = if (!parsed.debugBootstrap.isEmpty) {
      Interaction.ExecuteCode.newBuilder()
        .setCodeType(parsed.codeType)
        .setCode(parsed.code)
        .build()
        .toByteArray()
    } else {
      payloadBytes
    }
    lastExecuteFrame = buildExecuteFrame(replayPayload)
    return true
  }

  override fun replayLastExecute(): DebugServer.ReplayResult {
    val kit = kitAutoLuaDebugCtx
    if (kit == null || !kit.channel().isActive) {
      return DebugServer.ReplayResult.KIT_DISCONNECTED
    }
    val worker = workerAutoLuaDebugCtx
    if (worker == null || !worker.channel().isActive) {
      return DebugServer.ReplayResult.WORKER_DISCONNECTED
    }
    val frame = lastExecuteFrame ?: return DebugServer.ReplayResult.NO_SCRIPT
    val port = listenPort
    if (port > 0) {
      Configure.setRemote("http://127.0.0.1:$port/")
    }
    UserInterfaceImp.instance.clearManualStartFromUi()
    val out = worker.alloc().buffer(frame.size)
    out.writeBytes(frame)
    worker.writeAndFlush(out)
    Log.i(TAG, "Replayed last remote ExecuteCode frame (${frame.size} bytes)")
    return DebugServer.ReplayResult.STARTED
  }


  @Volatile
  private var uiDebugKitListener :((Boolean)->Unit)? = null
  override fun setUIDebugKitListener(listener: (connection: Boolean) -> Unit) {
    uiDebugKitListener = listener
  }

  @Volatile
  private var kitDebugConnectionListener :((Boolean)->Unit)? = null
  override fun setKitDebugConnectionListener(listener: (connection: Boolean) -> Unit) {
    kitDebugConnectionListener = listener
  }

  @Volatile
  private var remoteScriptStartListener :(()->Unit)? = null
  override fun setRemoteScriptStartListener(listener: () -> Unit) {
    remoteScriptStartListener = listener
  }


  override fun startUIDebug() {
    sendAuthResponse(uiDebugCtx?:return,true)
  }


  private fun sendMessageToUIDebugWorker(msg:ByteBuf){
    try{
      val type = msg.readByte().toInt()
      val data = ByteArray(msg.readableBytes())
      msg.readBytes(data)
      Log.d(TAG,"send message to ui type:$type , data:${data.size}")
      handleUIDebugKitMessage?.invoke(type,data)
    }finally {
      msg.release()
    }
  }


}
