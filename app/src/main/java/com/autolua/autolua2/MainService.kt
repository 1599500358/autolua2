package com.autolua.autolua2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.PowerManager.WakeLock
import androidx.core.app.NotificationCompat
import com.autolua.autolua2.base.AppBootstrapImpl
import com.autolua.autolua2.base.Constants
import com.autolua.autolua2.extension.imp.UserInterfaceImp
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.engine.common.Observer
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy

class MainService : Service() {

  private lateinit var wakeLock: WakeLock
  private lateinit var notificationManager: NotificationManager
  private var currentWorkerState: AutoLuaEngine.State = AutoLuaEngine.State.IDLE

  private val workerObserver = object : Observer<AutoLuaEngine.State> {
    override fun onUpdate(data: AutoLuaEngine.State, flags: Int) {
      if (flags != AutoLuaEngine.Target.WORKER.value) return
      if (currentWorkerState != data) {
        currentWorkerState = data
        if (::notificationManager.isInitialized) {
          notificationManager.notify(Constants.ENGINE_SERVICE_NOTIFICATION_ID, buildNotification(data))
        }
      }
    }
  }

  private fun pendingFlags(): Int {
    return PendingIntent.FLAG_UPDATE_CURRENT or
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
  }

  private fun serviceActionIntent(actionName: String, requestCode: Int): PendingIntent {
    val intent = Intent(this, MainService::class.java).apply { action = actionName }
    return PendingIntent.getService(this, requestCode, intent, pendingFlags())
  }

  private fun stateLabel(state: AutoLuaEngine.State): String {
    return when (state) {
      AutoLuaEngine.State.IDLE -> "空闲"
      AutoLuaEngine.State.STARTING -> "启动中"
      AutoLuaEngine.State.RUNNING -> "运行中"
      AutoLuaEngine.State.STOPPING -> "停止中"
      AutoLuaEngine.State.PAUSING -> "暂停中"
      AutoLuaEngine.State.PAUSED -> "已暂停"
      AutoLuaEngine.State.RESUMING -> "恢复中"
    }
  }

  private fun buildNotification(state: AutoLuaEngine.State): Notification {
    val title = AppBootstrapImpl.displayTitle
    val content = AppBootstrapImpl.notificationText(this, stateLabel(state))
    val contentIntent = AppBootstrapImpl.createNotificationContentIntent(this)

    val builder = NotificationCompat.Builder(this, Constants.FOREGROUND_SERVICE_CHANNEL_ID)
      .setContentTitle(title)
      .setSmallIcon(R.mipmap.ic_launcher_round)
      .setContentText(content)
      .setOngoing(true)
      .setSilent(true)
      .setOnlyAlertOnce(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setContentIntent(PendingIntent.getActivity(this, 1, contentIntent, pendingFlags()))

    when (state) {
      AutoLuaEngine.State.RUNNING, AutoLuaEngine.State.RESUMING -> {
        builder.addAction(0, "暂停", serviceActionIntent(ACTION_TOGGLE_PAUSE, 4))
        builder.addAction(0, "停止", serviceActionIntent(ACTION_STOP_SCRIPT, 5))
      }
      AutoLuaEngine.State.PAUSED, AutoLuaEngine.State.PAUSING -> {
        builder.addAction(0, "继续", serviceActionIntent(ACTION_TOGGLE_PAUSE, 4))
        builder.addAction(0, "停止", serviceActionIntent(ACTION_STOP_SCRIPT, 5))
      }
      else -> {
        builder.addAction(0, "显示悬浮球", serviceActionIntent(ACTION_SHOW_FLOAT, 3))
      }
    }
    builder.addAction(0, "退出", serviceActionIntent(ACTION_EXIT_APP, 2))
    return builder.build()
  }

  override fun onCreate() {
    super.onCreate()
    notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val notificationChannel = NotificationChannel(
        Constants.FOREGROUND_SERVICE_CHANNEL_ID,
        resources.getString(R.string.main_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        enableLights(false)
        setSound(null, null)
        setShowBadge(false)
        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
      }
      notificationManager.createNotificationChannel(notificationChannel)
    }

    currentWorkerState = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
    startForeground(Constants.ENGINE_SERVICE_NOTIFICATION_ID, buildNotification(currentWorkerState))
    AutoLuaEngineProxy.instance.addObserver(workerObserver)

    val powerManager = getSystemService(POWER_SERVICE) as PowerManager
    wakeLock = powerManager.newWakeLock(
      PowerManager.PARTIAL_WAKE_LOCK,
      "$packageName:MainServiceWakeLock"
    )
    wakeLock.setReferenceCounted(false)
    wakeLock.acquire()
  }

  override fun onDestroy() {
    super.onDestroy()
    AutoLuaEngineProxy.instance.removeObserver(workerObserver)
    if (::wakeLock.isInitialized && wakeLock.isHeld) {
      wakeLock.release()
    }
    FloatControllerImp.instance.hideAll()
    AppBootstrapImpl.onServiceDestroy(this)
    AutoLuaEngineProxy.instance.destroy()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_SHOW_FLOAT -> {
        FloatControllerImp.instance.show()
      }
      ACTION_TOGGLE_PAUSE -> {
        val st = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
        if (st == AutoLuaEngine.State.PAUSED) {
          AutoLuaEngineProxy.instance.resume()
        } else if (st == AutoLuaEngine.State.RUNNING) {
          AutoLuaEngineProxy.instance.pause()
        }
      }
      ACTION_STOP_SCRIPT -> {
        UserInterfaceImp.instance.cancelAllProjectUiWaits()
        AutoLuaEngineProxy.instance.interrupt()
      }
      ACTION_EXIT_APP -> {
        UserInterfaceImp.instance.cancelAllProjectUiWaits()
        AutoLuaEngineProxy.instance.interrupt()
        FloatControllerImp.instance.hideAll()
        if (::wakeLock.isInitialized && wakeLock.isHeld) {
          wakeLock.release()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
          stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
          @Suppress("DEPRECATION")
          stopForeground(true)
        }
        stopSelf()
        return START_NOT_STICKY
      }
    }
    return AppBootstrapImpl.serviceStartStickyMode
  }

  override fun onBind(intent: Intent): IBinder? = null

  companion object {
    const val ACTION_EXIT_APP = "com.autolua.autolua2.ACTION_EXIT_APP"
    const val ACTION_SHOW_FLOAT = "com.autolua.autolua2.ACTION_SHOW_FLOAT"
    const val ACTION_TOGGLE_PAUSE = "com.autolua.autolua2.ACTION_TOGGLE_PAUSE"
    const val ACTION_STOP_SCRIPT = "com.autolua.autolua2.ACTION_STOP_SCRIPT"
  }
}
