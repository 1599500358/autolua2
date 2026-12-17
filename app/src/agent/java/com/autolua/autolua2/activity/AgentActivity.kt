package com.autolua.autolua2.activity

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.addTextChangedListener
import com.autolua.autolua2.BuildConfig
import com.autolua.autolua2.MainService
import com.autolua.autolua2.base.Constants
import com.autolua.autolua2.databinding.ActivityAgentBinding
import com.autolua.autolua2.debug.DebugService
import com.autolua.autolua2.debug.DebugServiceImp
import com.autolua.autolua2.view.imp.FloatControllerImp
import com.autolua.engine.common.Observer
import com.autolua.engine.core.AutoLuaEngine
import com.autolua.engine.core.AutoLuaEngineProxy
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Minimal single-page PC-companion receiver replacing the legacy 3-tab MainActivity.
 */
class AgentActivity : AppCompatActivity() {
  private lateinit var binding: ActivityAgentBinding
  private lateinit var helper: PreferencesHelper

  private var bindDebug = false
  private var startOnBind = false
  private var isActivityResumed = false
  private var pendingHideOnDebugReady = false
  private var hideScheduled = false
  private var warnedMissingOverlay = false
  private var lastBackTime = 0L
  private var wifiExpanded = false

  @Volatile
  private var debugService: DebugService? = null

  private val debugServiceObserver: (DebugService.State, Int) -> Unit = { _, _ ->
    renderStatus()
  }

  private val engineObserver = object : Observer<AutoLuaEngine.State> {
    override fun onUpdate(data: AutoLuaEngine.State, flags: Int) {
      if (flags == AutoLuaEngine.Target.ENGINE.value || flags == AutoLuaEngine.Target.WORKER.value) {
        runOnUiThread { renderStatus() }
      }
    }
  }

  private val serviceConnection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
      val svc = service as DebugService
      debugService = svc
      svc.addObserver(debugServiceObserver)
      renderStatus()
      if (startOnBind) {
        startOnBind = false
        if (svc.getState() == DebugService.State.IDLE) {
          startDebugService(svc)
        }
      }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      debugService = null
      bindDebug = false
      startOnBind = false
      renderStatus()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    supportActionBar?.hide()
    activeInstance = WeakReference(this)
    helper = PreferencesHelper(this)
    ensureMainServiceRunning()

    binding = ActivityAgentBinding.inflate(layoutInflater)
    setContentView(binding.root)
    binding.agentVersion.text = "v${BuildConfig.VERSION_NAME} · PC 联调接收器（协议 v2）"

    setupWifiConfig()
    setupActions()
    AutoLuaEngineProxy.instance.addObserver(engineObserver)
    renderPermissions()
    renderStatus()

    onBackPressedDispatcher.addCallback(this) {
      val now = System.currentTimeMillis()
      if (now - lastBackTime < 3000L) {
        stopService(Intent(this@AgentActivity, DebugServiceImp::class.java))
        stopService(Intent(this@AgentActivity, MainService::class.java))
        finish()
      } else {
        lastBackTime = now
        Toast.makeText(this@AgentActivity, "再按一次退出 Agent", Toast.LENGTH_SHORT).show()
      }
    }

    maybeAutoStartDebug(intent)
  }

  private fun setupWifiConfig() {
    binding.wifiHeader.setOnClickListener {
      wifiExpanded = !wifiExpanded
      binding.wifiBody.visibility = if (wifiExpanded) View.VISIBLE else View.GONE
      binding.wifiToggleArrow.text = if (wifiExpanded) "收起 ▴" else "展开 ▾"
      if (wifiExpanded) {
        binding.myIp.text = "本机 IP：${resolveLocalIpv4()}"
      }
    }
    binding.listenPort.setText(helper.getInt("listenPort", Constants.DEBUG_PORT).toString())
    binding.listenPort.addTextChangedListener {
      helper.saveInt("listenPort", it?.toString()?.toIntOrNull() ?: Constants.DEBUG_PORT)
    }
    binding.debugToken.setText(helper.getString("debugToken", Constants.DEBUG_DEFAULT_TOKEN))
    binding.debugToken.addTextChangedListener {
      helper.saveString("debugToken", it?.toString() ?: "")
    }
    binding.switchBroadcastLocation.isChecked = helper.getBoolean("broadcastLocation", false)
    binding.switchBroadcastLocation.setOnCheckedChangeListener { _, checked ->
      helper.saveBoolean("broadcastLocation", checked)
    }
    binding.btnCopyToken.setOnClickListener {
      val token = binding.debugToken.text?.toString() ?: ""
      val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      cm.setPrimaryClip(ClipData.newPlainText("autolua2_token", token))
      Toast.makeText(this, "已复制 Token", Toast.LENGTH_SHORT).show()
    }
  }

  private fun setupActions() {
    binding.btnToggleDebug.setOnClickListener {
      val svc = debugService
      if (svc == null) {
        if (!bindDebug) {
          bindDebug = true
          startOnBind = true
          setConfigEditable(false)
          val svcIntent = Intent(this, DebugServiceImp::class.java)
          startService(svcIntent)
          bindService(svcIntent, serviceConnection, 0)
        }
        return@setOnClickListener
      }
      when (svc.getState()) {
        DebugService.State.IDLE -> startDebugService(svc)
        DebugService.State.RUNNING -> svc.stop()
        else -> {}
      }
    }
    binding.btnShowFloat.setOnClickListener {
      if (canDrawOverlays()) {
        FloatControllerImp.instance.show()
      } else {
        openOverlaySettings()
      }
    }
    binding.btnOpenLog.setOnClickListener {
      FloatControllerImp.instance.showLogWindow()
    }
    binding.btnGrantOverlay.setOnClickListener { openOverlaySettings() }
    binding.btnGrantNotif.setOnClickListener {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 301)
      }
    }
  }

  private fun startDebugService(service: DebugService) {
    val port = binding.listenPort.text?.toString()?.toIntOrNull() ?: Constants.DEBUG_PORT
    val token = binding.debugToken.text?.toString() ?: Constants.DEBUG_DEFAULT_TOKEN
    val broadcast = binding.switchBroadcastLocation.isChecked
    service.set(port, token, broadcast)
    service.start()
  }

  private fun setConfigEditable(editable: Boolean) {
    binding.listenPort.isEnabled = editable
    binding.debugToken.isEnabled = editable
    binding.switchBroadcastLocation.isEnabled = editable
  }

  private fun renderPermissions() {
    val overlayOk = canDrawOverlays()
    binding.permOverlayStatus.text = if (overlayOk) "悬浮窗权限：已授权" else "悬浮窗权限：未授权（悬浮球必需）"
    binding.btnGrantOverlay.visibility = if (overlayOk) View.GONE else View.VISIBLE

    val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
      ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    binding.permNotifStatus.text = if (notifOk) "通知权限：已授权" else "通知权限：未授权（用于通知栏恢复）"
    binding.btnGrantNotif.visibility = if (notifOk) View.GONE else View.VISIBLE
  }

  private fun renderStatus() {
    val dbgState = debugService?.getState()
      ?: if (DebugServiceImp.isRunning) DebugService.State.RUNNING else DebugService.State.IDLE
    val connected = DebugServiceImp.isKitConnected
    val port = if (DebugServiceImp.isRunning) DebugServiceImp.activePort else helper.getInt("listenPort", Constants.DEBUG_PORT)
    val ip = resolveLocalIpv4()

    when {
      connected -> {
        binding.statusPill.text = "PC 已连接"
        binding.statusPill.setBackgroundColor(Color.parseColor("#166534"))
        binding.statusPill.setTextColor(Color.parseColor("#DCFCE7"))
        binding.statusDetail.text = "已与 AutoLua2 Studio 建立联调通道（端口 $port）。"
      }
      dbgState == DebugService.State.RUNNING -> {
        binding.statusPill.text = "等待 Studio 连接"
        binding.statusPill.setBackgroundColor(Color.parseColor("#1E40AF"))
        binding.statusPill.setTextColor(Color.parseColor("#DBEAFE"))
        binding.statusDetail.text = "ADB 自动连接已就绪；如需 Wi-Fi 直连请连接 $ip:$port。"
      }
      dbgState == DebugService.State.STARTING -> {
        binding.statusPill.text = "正在启动..."
        binding.statusPill.setBackgroundColor(Color.parseColor("#334155"))
        binding.statusPill.setTextColor(Color.parseColor("#E2E8F0"))
      }
      dbgState == DebugService.State.STOPPING -> {
        binding.statusPill.text = "正在停止..."
        binding.statusPill.setBackgroundColor(Color.parseColor("#334155"))
        binding.statusPill.setTextColor(Color.parseColor("#E2E8F0"))
      }
      else -> {
        binding.statusPill.text = "调试服务已停止"
        binding.statusPill.setBackgroundColor(Color.parseColor("#334155"))
        binding.statusPill.setTextColor(Color.parseColor("#CBD5E1"))
        binding.statusDetail.text = "通过 USB/ADB 连接后，AutoLua2 Studio 将自动拉起服务并转发端口。"
      }
    }

    when (dbgState) {
      DebugService.State.IDLE -> {
        binding.btnToggleDebug.isEnabled = true
        binding.btnToggleDebug.text = "启动调试服务"
        binding.btnToggleDebug.setBackgroundColor(Color.parseColor("#2563EB"))
        setConfigEditable(true)
      }
      DebugService.State.RUNNING -> {
        binding.btnToggleDebug.isEnabled = true
        binding.btnToggleDebug.text = "停止调试服务"
        binding.btnToggleDebug.setBackgroundColor(Color.parseColor("#DC2626"))
        setConfigEditable(false)
      }
      else -> {
        binding.btnToggleDebug.isEnabled = false
        setConfigEditable(false)
      }
    }

    val eng = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.ENGINE)
    val worker = AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.WORKER)
    val modeLabel = com.autolua.autolua2.base.EngineBackendSelector.activeModeLabel()
    val engLabel = if (eng == AutoLuaEngine.State.RUNNING) "已就绪 ($modeLabel)" else eng.name
    binding.engineStatus.text = "引擎：$engLabel · 脚本：${worker.name}"
    if (wifiExpanded) {
      binding.myIp.text = "本机 IP：$ip"
    }
  }

  private fun bindIfServiceActive() {
    if (bindDebug || debugService != null || !DebugServiceImp.isActive) return
    startOnBind = false
    bindDebug = bindService(Intent(this, DebugServiceImp::class.java), serviceConnection, 0)
  }

  override fun onResume() {
    super.onResume()
    isActivityResumed = true
    hideScheduled = false
    bindIfServiceActive()
    renderPermissions()
    renderStatus()
    if (pendingHideOnDebugReady) {
      tryHideIfDebugReady(forceFromStudioEvent = false)
    }
  }

  override fun onPause() {
    isActivityResumed = false
    hideScheduled = false
    super.onPause()
  }

  override fun onDestroy() {
    if (activeInstance?.get() === this) {
      activeInstance = null
    }
    AutoLuaEngineProxy.instance.removeObserver(engineObserver)
    val svc = debugService
    svc?.removeObserver(debugServiceObserver)
    if (bindDebug || svc != null) {
      runCatching { unbindService(serviceConnection) }
      bindDebug = false
      debugService = null
    }
    super.onDestroy()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    if (!maybeAutoStartDebug(intent)) {
      pendingHideOnDebugReady = false
      hideScheduled = false
    }
    renderStatus()
  }

  private fun ensureMainServiceRunning() {
    val serviceIntent = Intent(this, MainService::class.java)
    try {
      startService(serviceIntent)
    } catch (_: IllegalStateException) {
      try {
        ContextCompat.startForegroundService(this, serviceIntent)
      } catch (e2: IllegalStateException) {
        Log.w(TAG, "Failed to start MainService", e2)
      }
    }
  }

  private fun maybeAutoStartDebug(launchIntent: Intent?): Boolean {
    if (launchIntent?.getBooleanExtra(EXTRA_AUTO_START_DEBUG, false) == true) {
      launchIntent.removeExtra(EXTRA_AUTO_START_DEBUG)
      pendingHideOnDebugReady = true
      warnedMissingOverlay = false
      startService(Intent(this, DebugServiceImp::class.java).apply {
        action = DebugServiceImp.ACTION_AUTO_START
      })
      bindIfServiceActive()
      tryHideIfDebugReady(forceFromStudioEvent = false)
      return true
    }
    return false
  }

  private fun canDrawOverlays(): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
  }

  private fun openOverlaySettings() {
    try {
      startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    } catch (e: Exception) {
      Log.w(TAG, "Failed to open overlay settings", e)
    }
  }

  private fun isDebugEnvironmentReady(): Boolean {
    return AutoLuaEngineProxy.instance.getState(AutoLuaEngine.Target.ENGINE) == AutoLuaEngine.State.RUNNING &&
      DebugServiceImp.isRunning
  }

  private fun tryHideIfDebugReady(forceFromStudioEvent: Boolean) {
    if (!isActivityResumed || isFinishing || isDestroyed) return
    if (!forceFromStudioEvent && !pendingHideOnDebugReady) return
    if (!isDebugEnvironmentReady()) {
      if (forceFromStudioEvent) {
        pendingHideOnDebugReady = true
      }
      return
    }
    if (!canDrawOverlays()) {
      if (!warnedMissingOverlay) {
        warnedMissingOverlay = true
        Toast.makeText(this, "调试环境已就绪，请先授予悬浮窗权限以自动隐藏界面", Toast.LENGTH_SHORT).show()
      }
      return
    }
    if (hideScheduled) return
    hideScheduled = true
    window.decorView.post {
      if (!isActivityResumed || isFinishing || isDestroyed ||
        (!forceFromStudioEvent && !pendingHideOnDebugReady) ||
        !isDebugEnvironmentReady() || !canDrawOverlays()
      ) {
        hideScheduled = false
        return@post
      }
      pendingHideOnDebugReady = false
      warnedMissingOverlay = false
      FloatControllerImp.instance.show()
      if (moveTaskToBack(true)) {
        Toast.makeText(
          applicationContext,
          "调试环境已就绪，已隐藏界面（点击悬浮控制球可操作脚本）",
          Toast.LENGTH_SHORT
        ).show()
      } else {
        hideScheduled = false
      }
    }
  }

  private fun resolveLocalIpv4(): String {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val lp = cm.getLinkProperties(cm.activeNetwork)
        val addr = lp?.linkAddresses?.map { it.address }?.filterIsInstance<Inet4Address>()?.lastOrNull()
        if (addr?.hostAddress != null) return addr.hostAddress!!
      }
      val interfaces = NetworkInterface.getNetworkInterfaces()
      while (interfaces.hasMoreElements()) {
        val iface = interfaces.nextElement()
        if (iface.isLoopback || !iface.isUp) continue
        val addrs = iface.inetAddresses
        while (addrs.hasMoreElements()) {
          val a = addrs.nextElement()
          if (a is Inet4Address && a.hostAddress != null) return a.hostAddress!!
        }
      }
    } catch (_: Throwable) {
    }
    return "无"
  }

  companion object {
    private const val TAG = "AgentActivity"
    const val EXTRA_AUTO_START_DEBUG = "AUTO_START_DEBUG"
    @Volatile
    private var activeInstance: WeakReference<AgentActivity>? = null

    fun notifyStatusChanged() {
      val activity = activeInstance?.get() ?: return
      activity.runOnUiThread { activity.renderStatus() }
    }

    fun notifyDebugServiceRunning() {
      val activity = activeInstance?.get() ?: return
      activity.runOnUiThread {
        activity.bindIfServiceActive()
        activity.renderStatus()
        activity.tryHideIfDebugReady(forceFromStudioEvent = false)
      }
    }

    fun notifyDebugReadyToHide() {
      val activity = activeInstance?.get() ?: return
      activity.runOnUiThread {
        activity.renderStatus()
        activity.tryHideIfDebugReady(forceFromStudioEvent = true)
      }
    }
  }
}
