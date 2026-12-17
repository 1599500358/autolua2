package com.autolua.autolua2.base

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.content.Intent
import com.autolua.autolua2.view.imp.FloatControllerImp

interface AppBootstrap {
  val isDebugAgent: Boolean
  val mlseDebugEnabled: Boolean
  val serviceStartStickyMode: Int
  val showErrorToastOnScriptError: Boolean
  val promptOverlayOnSplash: Boolean
  val promptNotificationOnSplash: Boolean
  val allowSplashOnDeniedStorage: Boolean
  val displayTitle: String
  val uiEntry: String
  val preloadEntry: String
  val hasCustomSplash: Boolean

  fun preloadConfig(context: Context) {}
  fun loadCustomSplashBitmap(context: Context): Bitmap? = null
  fun onAppCreate(app: Application) {}
  fun configureFloat(fc: FloatControllerImp, context: Context) {}
  fun onSplashReady(activity: Activity, intent: Intent?)
  /**
   * Returns true if the flavor handled starting/replaying the script itself.
   * Returns false to run the default AutoLuaEngineProxy start + startTask flow.
   */
  fun onFloatPrimaryStart(context: Context): Boolean = false
  fun onFloatOpenConfig(context: Context)
  fun createNotificationContentIntent(context: Context): Intent
  fun notificationText(context: Context, stateLabel: String): String
  fun shouldShowFloatBeforeEngineReady(): Boolean = true
  fun resolveProjectUiRoot(context: Context): String?
  fun onProjectUiDestroyed() {}
  fun onServiceDestroy(context: Context) {}
  fun onVolumeKeyPressed(keyCode: Int): Boolean = false
}
