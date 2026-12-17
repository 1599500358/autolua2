package com.autolua.autolua2.extension.imp

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.autolua.autolua2.base.Configure
import com.autolua.autolua2.extension.AppService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class AppServiceImp private constructor() : AppService {
  private lateinit var appContext: Context

  @SuppressLint("StaticFieldLeak")
  companion object {
    private const val TAG = "AppServiceImp"
    val instance: AppServiceImp by lazy { AppServiceImp() }
  }

  fun init(context: Context) {
    appContext = context.applicationContext
  }

  override fun getPackageName(): String = appContext.packageName

  override fun getAppName(): String {
    return try {
      val pm = appContext.packageManager
      val info = pm.getApplicationInfo(appContext.packageName, 0)
      pm.getApplicationLabel(info)?.toString() ?: appContext.packageName
    } catch (_: Throwable) {
      appContext.packageName
    }
  }

  override fun getVersionName(): String {
    return try {
      val pInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
      pInfo.versionName ?: "1.0.0"
    } catch (_: Throwable) {
      "1.0.0"
    }
  }

  @Suppress("DEPRECATION")
  override fun getVersionCode(): Long {
    return try {
      val pInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pInfo.longVersionCode else pInfo.versionCode.toLong()
    } catch (_: Throwable) {
      1L
    }
  }

  override fun isInstalled(packageName: String): Boolean {
    if (packageName.isBlank()) return false
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        appContext.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        appContext.packageManager.getPackageInfo(packageName, 0)
      }
      true
    } catch (_: Throwable) {
      false
    }
  }

  override fun launch(packageName: String): Boolean {
    if (packageName.isBlank()) return false
    return try {
      val intent = appContext.packageManager.getLaunchIntentForPackage(packageName) ?: return false
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      appContext.startActivity(intent)
      true
    } catch (t: Throwable) {
      Log.w(TAG, "launch($packageName) failed", t)
      false
    }
  }

  override fun openUrl(url: String): Boolean {
    if (url.isBlank()) return false
    return try {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      appContext.startActivity(intent)
      true
    } catch (t: Throwable) {
      Log.w(TAG, "openUrl($url) failed", t)
      false
    }
  }

  override fun toast(message: String, duration: Int) {
    UserInterfaceImp.instance.showToast(message, duration)
  }

  @Suppress("DEPRECATION")
  @SuppressLint("MissingPermission")
  override fun vibrate(durationMs: Long) {
    val ms = durationMs.coerceIn(1L, 10_000L)
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
      } else {
        val v = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          v?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
          v?.vibrate(ms)
        }
      }
    } catch (t: Throwable) {
      Log.w(TAG, "vibrate($ms) failed", t)
    }
  }

  private fun <T> runOnMainSync(block: () -> T): T {
    return if (Looper.myLooper() == Looper.getMainLooper()) {
      block()
    } else {
      runBlocking(Dispatchers.Main) { block() }
    }
  }

  override fun getClipboard(): String {
    return try {
      runOnMainSync {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        if (clip != null && clip.itemCount > 0) {
          clip.getItemAt(0)?.coerceToText(appContext)?.toString() ?: ""
        } else {
          ""
        }
      }
    } catch (t: Throwable) {
      Log.w(TAG, "getClipboard failed", t)
      ""
    }
  }

  override fun setClipboard(text: String) {
    try {
      runOnMainSync {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("autolua2", text))
      }
    } catch (t: Throwable) {
      Log.w(TAG, "setClipboard failed", t)
    }
  }

  override fun getStorageDir(): String {
    return Configure.localRootDir
      ?: (appContext.getExternalFilesDir(null) ?: appContext.filesDir).absolutePath
  }

  override fun onRelease() {
    // No per-session resources to release.
  }
}
