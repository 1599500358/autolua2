package com.autolua.autolua2.mln.ud

import com.autolua.autolua2.activity.ProjectActivity
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.extension.imp.AppServiceImp
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import com.immomo.mls.annotation.LuaBridge
import com.immomo.mls.annotation.LuaClass
import com.immomo.mls.util.JsonUtil
import org.json.JSONObject
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaBoolean
import org.luaj.vm2.LuaNumber
import org.luaj.vm2.LuaString
import org.luaj.vm2.LuaValue
import java.io.File

@LuaClass(gcByLua = false)
class UI(globals: Globals) {
  init {
    LuaJson.install(globals)
  }

  private fun luaValue2Any(v: LuaValue?): Any? {
    if (v == null) return null
    return when (v.type()) {
      LuaValue.LUA_TNONE -> null
      LuaValue.LUA_TNIL -> null
      LuaValue.LUA_TBOOLEAN -> v.toBoolean()
      LuaValue.LUA_TNUMBER -> {
        val d = v.toDouble()
        if (d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) d.toLong() else d
      }
      LuaValue.LUA_TSTRING -> v.toJavaString()
      LuaValue.LUA_TTABLE -> {
        val map = mutableMapOf<String, Any?>()
        val t = v.toLuaTable()
        for (kv in t) {
          val k = luaValue2Any(kv.key)?.toString() ?: continue
          map[k] = luaValue2Any(kv.value)
        }
        map
      }
      else -> v
    }
  }

  private fun resolveConfigFile(): File? {
    val root = Configure.localRootDir
      ?: com.autolua.autolua2.MainApp.getInstance().let { app ->
        File(app.getExternalFilesDir(null) ?: app.filesDir, "debug_ui").absolutePath
      }
    return File(root, "res/config.json")
  }

  private fun readConfigJson(): JSONObject {
    val file = resolveConfigFile() ?: return JSONObject()
    if (!file.isFile) return JSONObject()
    return try {
      JSONObject(file.readText(Charsets.UTF_8))
    } catch (_: Throwable) {
      JSONObject()
    }
  }

  private fun writeConfigJson(obj: JSONObject): Boolean {
    val file = resolveConfigFile() ?: return false
    return try {
      com.autolua.autolua2.base.ProjectUiHelper.writeBytesReplacing(
        file,
        obj.toString(2).toByteArray(Charsets.UTF_8)
      )
      true
    } catch (_: Throwable) {
      false
    }
  }

  @LuaBridge
  fun putSignal(signal: String, data: LuaValue) {
    UserInterfaceImp.instance.putSignal(signal, luaValue2Any(data))
  }

  @LuaBridge
  fun toast(message: String, duration: Int) {
    UserInterfaceImp.instance.showToast(message, duration)
  }

  @LuaBridge
  fun getState(): Int {
    return AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER).value
  }

  @LuaBridge
  fun getAppInfo(globals: Globals): LuaValue {
    val info = JSONObject().apply {
      put("packageName", AppServiceImp.instance.getPackageName())
      put("appName", AppServiceImp.instance.getAppName())
      put("versionName", AppServiceImp.instance.getVersionName())
      put("versionCode", AppServiceImp.instance.getVersionCode())
    }
    return JsonUtil.toLuaTable(globals, info)
  }

  @LuaBridge
  fun close(result: String?) {
    val resolved = result?.takeIf { it.isNotBlank() } ?: "cancel"
    if (com.autolua.autolua2.view.imp.ProjectUiOverlay.isWaiting) {
      com.autolua.autolua2.view.imp.ProjectUiOverlay.closeActiveWait(null, resolved)
    } else {
      com.autolua.autolua2.view.imp.ProjectUiOverlay.hide()
    }
    ProjectActivity.closeActiveWait(null, resolved)
  }

  @LuaBridge
  fun getConfig(globals: Globals, key: String?): LuaValue {
    val obj = readConfigJson()
    if (key.isNullOrEmpty()) {
      return JsonUtil.toLuaTable(globals, obj)
    }
    if (!obj.has(key) || obj.isNull(key)) {
      return LuaValue.Nil()
    }
    return when (val v = obj.get(key)) {
      is Boolean -> LuaBoolean.valueOf(v)
      is Number -> LuaNumber.valueOf(v.toDouble())
      is String -> LuaString.valueOf(v)
      is JSONObject -> JsonUtil.toLuaTable(globals, v)
      is org.json.JSONArray -> JsonUtil.toLuaTable(globals, v)
      else -> LuaString.valueOf(v.toString())
    }
  }

  @LuaBridge
  fun setConfig(key: String?, value: LuaValue?): Boolean {
    val obj = if (key.isNullOrEmpty()) {
      val map = luaValue2Any(value) as? Map<*, *> ?: return false
      JSONObject(map)
    } else {
      readConfigJson().apply {
        val converted = luaValue2Any(value)
        if (converted == null) remove(key) else put(key, JSONObject.wrap(converted))
      }
    }
    return writeConfigJson(obj)
  }

  companion object {
    const val LUA_CLASS_NAME = "UI"
  }
}