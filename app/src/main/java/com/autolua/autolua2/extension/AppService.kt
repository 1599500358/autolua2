package com.autolua.autolua2.extension

import com.autolua.engine.base.Releasable

interface AppService : Releasable {
  fun getPackageName(): String
  fun getAppName(): String
  fun getVersionName(): String
  fun getVersionCode(): Long
  fun isInstalled(packageName: String): Boolean
  fun launch(packageName: String): Boolean
  fun openUrl(url: String): Boolean
  fun toast(message: String, duration: Int)
  fun vibrate(durationMs: Long)
  fun getClipboard(): String
  fun setClipboard(text: String)
  fun getStorageDir(): String
}
