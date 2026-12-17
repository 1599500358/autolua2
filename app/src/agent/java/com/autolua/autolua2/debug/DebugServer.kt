package com.autolua.autolua2.debug

import com.autolua.engine.common.Observable

interface DebugServer : Observable<DebugServer.State> {
  fun getState():State
  fun start(port:Int,auth:String, callback: (success:Boolean) -> Unit)
  fun stop()


  fun setUIDebugKitListener(listener:(connection:Boolean) -> Unit)
  fun setKitDebugConnectionListener(listener:(connection:Boolean) -> Unit)
  fun setRemoteScriptStartListener(listener:() -> Unit)
  fun startUIDebug()

  fun sendMessageToUIDebugKit(type:Int, data:ByteArray)
  fun setUIDebugKitMessageHandler(handler: (type:Int, data:ByteArray) -> Unit)
  fun requestUICode(path:String): ByteArray?

  fun replayLastExecute(): ReplayResult

  enum class ReplayResult {
    STARTED,
    NO_SCRIPT,
    KIT_DISCONNECTED,
    WORKER_DISCONNECTED
  }

  enum class State{
    IDLE,
    STARTING,
    RUNNING,
    STOPPING
  }
}