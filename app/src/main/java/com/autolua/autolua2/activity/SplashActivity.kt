package com.autolua.autolua2.activity

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.autolua.autolua2.R
import com.autolua.autolua2.base.AppBootstrapImpl

@SuppressLint("CustomSplashScreen")
class SplashActivity : AppCompatActivity() {
  private var isSkip = false
  private val overlayPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
  ) {
    start()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    supportActionBar?.hide()
    enableEdgeToEdge()
    setContentView(R.layout.activity_splash)
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
      val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
      insets
    }
    bindBranding()
    checkPermission()
  }

  @SuppressLint("DiscouragedApi")
  private fun bindBranding() {
    findViewById<TextView>(R.id.splash_title)?.text = AppBootstrapImpl.displayTitle
    if (AppBootstrapImpl.hasCustomSplash) {
      val bmp = AppBootstrapImpl.loadCustomSplashBitmap(this)
      if (bmp != null) {
        findViewById<ImageView>(R.id.splash_image)?.apply {
          setImageBitmap(bmp)
          visibility = View.VISIBLE
        }
        findViewById<View>(R.id.splash_fallback)?.visibility = View.GONE
        return
      }
      val resId = resources.getIdentifier("bg_standalone_splash", "drawable", packageName)
      if (resId != 0) {
        findViewById<ImageView>(R.id.splash_image)?.apply {
          setImageResource(resId)
          visibility = View.VISIBLE
        }
        findViewById<View>(R.id.splash_fallback)?.visibility = View.GONE
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    isSkip = false
    checkPermission()
  }

  private fun start() {
    if (isSkip) return
    isSkip = true
    AppBootstrapImpl.onSplashReady(this, intent)
  }

  override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<out String>,
    grantResults: IntArray
  ) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    if (requestCode == REQUEST_CODE_PERMISSION) {
      if (AppBootstrapImpl.allowSplashOnDeniedStorage ||
        (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
      ) {
        promptOverlayPermissionOrStart()
      } else {
        Log.d(TAG, "onRequestPermissionsResult: permission denied")
        promptOverlayPermissionOrStart()
      }
    }
  }

  override fun onPause() {
    super.onPause()
    if (isSkip && !isFinishing) {
      finish()
    }
  }

  private fun promptOverlayPermissionOrStart() {
    if (AppBootstrapImpl.promptOverlayOnSplash &&
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
      !Settings.canDrawOverlays(this)
    ) {
      val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
      if (!prefs.getBoolean(KEY_ASKED_OVERLAY, false)) {
        prefs.edit().putBoolean(KEY_ASKED_OVERLAY, true).apply()
        AlertDialog.Builder(this)
          .setTitle("需要悬浮窗权限")
          .setMessage("开启「显示在其他应用的上层」后，可通过悬浮控制球随时启停、暂停脚本并查看实时日志。")
          .setCancelable(false)
          .setPositiveButton("去开启") { _, _ ->
            try {
              val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
              )
              overlayPermissionLauncher.launch(intent)
            } catch (e: Exception) {
              Log.w(TAG, "Failed to open overlay permission settings", e)
              start()
            }
          }
          .setNegativeButton("暂不开启") { _, _ -> start() }
          .show()
        return
      }
    }
    start()
  }

  private fun checkPermission() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      if (AppBootstrapImpl.promptNotificationOnSplash && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val granted = ActivityCompat.checkSelfPermission(
          this, android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!granted && !prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) {
          prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
          ActivityCompat.requestPermissions(
            this,
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_CODE_PERMISSION
          )
          return
        }
      }
      promptOverlayPermissionOrStart()
      return
    }
    try {
      val permission = ActivityCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
      if (permission != PackageManager.PERMISSION_GRANTED) {
        ActivityCompat.requestPermissions(this, PERMISSION_STORAGE, REQUEST_CODE_PERMISSION)
      } else {
        promptOverlayPermissionOrStart()
      }
    } catch (e: Exception) {
      Log.e(TAG, "checkPermission: ", e)
      promptOverlayPermissionOrStart()
    }
  }

  companion object {
    private const val TAG = "SplashActivity"
    private const val REQUEST_CODE_PERMISSION = 100
    private const val PREFS_NAME = "standalone_prefs"
    private const val KEY_ASKED_NOTIFICATIONS = "asked_post_notifications"
    private const val KEY_ASKED_OVERLAY = "asked_overlay_permission"
    const val EXTRA_OPEN_UI_ONLY = "OPEN_UI_ONLY"
    const val EXTRA_AUTO_START_DEBUG = "AUTO_START_DEBUG"
    private val PERMISSION_STORAGE = arrayOf(
      android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
      android.Manifest.permission.READ_EXTERNAL_STORAGE
    )
  }
}
