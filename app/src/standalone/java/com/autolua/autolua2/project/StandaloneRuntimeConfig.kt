package com.autolua.autolua2.project

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import com.autolua.autolua2.BuildConfig
import org.json.JSONObject

/**
 * Runtime metadata loaded from `assets/standalone_project/package.json` with BuildConfig fallbacks.
 * Reading package.json at runtime allows Studio's template APK repackager to customize appName,
 * entries, launchMode, preserveConfigPaths, splash, float icon/behavior, and description without
 * recompiling BuildConfig.class or resources.arsc.
 */
data class StandaloneConfig(
  val projectName: String,
  val projectVersion: String,
  val versionCode: Int,
  val description: String,
  val appName: String,
  val initEntry: String,
  val mainEntry: String,
  val uiEntry: String,
  val preloadEntry: String,
  val launchMode: String,
  val preserveConfigPaths: List<String>,
  val splashAssetPath: String,
  val floatIconAssetPath: String,
  val floatDockSide: String,
  val floatYRatio: Float,
  val floatAutoHideMs: Long,
  val floatIdleAlpha: Float,
  val floatHudEnabled: Boolean,
  val floatVolumeKeyAction: String,
  val bytecode: Boolean,
  val encrypt: Boolean,
) {
  val hasCustomSplash: Boolean
    get() = splashAssetPath.isNotEmpty() || BuildConfig.HAS_CUSTOM_SPLASH

  val hasCustomFloatIcon: Boolean
    get() = floatIconAssetPath.isNotEmpty() || BuildConfig.HAS_CUSTOM_FLOAT_ICON
}

object StandaloneRuntimeConfig {
  private const val TAG = "StandaloneConfig"
  private const val ASSET_ROOT = "standalone_project"

  @Volatile
  private var cached: StandaloneConfig? = null

  private fun normalizeRel(raw: String?): String {
    if (raw == null) return ""
    val clean = raw.replace('\\', '/').trim().removePrefix("./")
    if (clean.contains("..")) return ""
    return clean
  }

  private fun defaultFromBuildConfig(): StandaloneConfig {
    val preserve = BuildConfig.STANDALONE_PRESERVE_PATHS
      .lineSequence()
      .map { normalizeRel(it) }
      .filter { it.isNotEmpty() }
      .toList()
      .ifEmpty { listOf("res/config.json") }
    return StandaloneConfig(
      projectName = BuildConfig.STANDALONE_PROJECT_NAME.ifBlank { "standalone" },
      projectVersion = BuildConfig.STANDALONE_PROJECT_VERSION.ifBlank { BuildConfig.VERSION_NAME },
      versionCode = BuildConfig.VERSION_CODE,
      description = BuildConfig.STANDALONE_PROJECT_DESCRIPTION,
      appName = BuildConfig.STANDALONE_APP_NAME.ifBlank { BuildConfig.STANDALONE_PROJECT_NAME },
      initEntry = BuildConfig.STANDALONE_INIT_ENTRY,
      mainEntry = BuildConfig.STANDALONE_MAIN_ENTRY.ifBlank { "src/main.lua" },
      uiEntry = BuildConfig.STANDALONE_UI_ENTRY.ifBlank { "ui/main.lua" },
      preloadEntry = BuildConfig.STANDALONE_PRELOAD_ENTRY.ifBlank { "ui/init.lua" },
      launchMode = BuildConfig.STANDALONE_LAUNCH_MODE.ifBlank { "showUiThenRun" },
      preserveConfigPaths = preserve,
      splashAssetPath = "",
      floatIconAssetPath = "",
      floatDockSide = BuildConfig.FLOAT_DOCK_SIDE.ifBlank { "right" },
      floatYRatio = BuildConfig.FLOAT_Y_RATIO.coerceIn(0f, 1f),
      floatAutoHideMs = BuildConfig.FLOAT_AUTO_HIDE_MS.coerceAtLeast(0L),
      floatIdleAlpha = BuildConfig.FLOAT_IDLE_ALPHA.coerceIn(0.1f, 1f),
      floatHudEnabled = BuildConfig.FLOAT_HUD_ENABLED,
      floatVolumeKeyAction = BuildConfig.FLOAT_VOLUME_KEY_ACTION.ifBlank { "none" },
      bytecode = false,
      encrypt = false,
    )
  }

  fun current(): StandaloneConfig = cached ?: defaultFromBuildConfig()

  @Synchronized
  fun get(context: Context): StandaloneConfig {
    cached?.let { return it }
    val loaded = load(context.applicationContext)
    cached = loaded
    return loaded
  }

  private fun readInstalledVersion(context: Context): Pair<String?, Int?> {
    return try {
      val pm = context.packageManager
      val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(context.packageName, 0)
      }
      val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        pi.longVersionCode.toInt()
      } else {
        @Suppress("DEPRECATION")
        pi.versionCode
      }
      pi.versionName to vc
    } catch (_: Throwable) {
      null to null
    }
  }

  private fun assetExists(context: Context, rel: String): Boolean {
    if (rel.isEmpty() || rel.startsWith("/") || rel.contains(":")) return false
    return try {
      context.assets.open("$ASSET_ROOT/$rel").use { true }
    } catch (_: Throwable) {
      false
    }
  }

  private fun load(context: Context): StandaloneConfig {
    val fallback = defaultFromBuildConfig()
    val (pkgVerName, pkgVerCode) = readInstalledVersion(context)
    val jsonText = try {
      context.assets.open("$ASSET_ROOT/package.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (t: Throwable) {
      Log.w(TAG, "Unable to read bundled package.json, falling back to BuildConfig: ${t.message}")
      return fallback.copy(
        projectVersion = pkgVerName?.takeIf { it.isNotBlank() } ?: fallback.projectVersion,
        versionCode = pkgVerCode?.takeIf { it > 0 } ?: fallback.versionCode,
      )
    }

    return try {
      val root = JSONObject(jsonText)
      val androidObj = root.optJSONObject("android")
      val floatObj = root.optJSONObject("float")
      val buildObj = root.optJSONObject("build")

      val projectName = root.optString("name", "").trim().ifEmpty { fallback.projectName }
      val version = root.optString("version", "").trim()
        .ifEmpty { pkgVerName?.trim().orEmpty() }
        .ifEmpty { fallback.projectVersion }
      val versionCode = androidObj?.optInt("versionCode", 0)?.takeIf { it > 0 }
        ?: pkgVerCode?.takeIf { it > 0 }
        ?: fallback.versionCode
      val description = if (root.has("description")) root.optString("description", "").trim() else fallback.description
      val appName = androidObj?.optString("appName", "")?.trim()?.ifEmpty { projectName } ?: projectName

      val initEntry = if (root.has("initEntry")) {
        normalizeRel(root.optString("initEntry", ""))
      } else {
        fallback.initEntry
      }
      val mainEntry = normalizeRel(root.optString("mainEntry", "")).ifEmpty { fallback.mainEntry }
      val uiEntry = normalizeRel(root.optString("uiEntry", "")).ifEmpty { fallback.uiEntry }
      val preloadEntry = normalizeRel(root.optString("preloadEntry", "")).ifEmpty { fallback.preloadEntry }

      val launchMode = androidObj?.optString("launchMode", "")?.trim()?.ifEmpty { fallback.launchMode }
        ?: fallback.launchMode

      val preserveList = mutableListOf<String>()
      val preserveArr = androidObj?.optJSONArray("preserveConfigPaths")
      if (preserveArr != null) {
        for (i in 0 until preserveArr.length()) {
          val item = normalizeRel(preserveArr.optString(i, ""))
          if (item.isNotEmpty()) preserveList.add(item)
        }
      }

      val splashCand = normalizeRel(androidObj?.optString("splash", ""))
      val splashAsset = if (assetExists(context, splashCand)) splashCand else ""
      val floatIconCand = normalizeRel(floatObj?.optString("icon", ""))
      val floatIconAsset = if (assetExists(context, floatIconCand)) floatIconCand else ""

      val dockSide = floatObj?.optString("dockSide", "")?.trim()?.lowercase()
        ?.takeIf { it == "left" || it == "right" } ?: fallback.floatDockSide
      val yRatio = if (floatObj != null && floatObj.has("yRatio")) {
        floatObj.optDouble("yRatio", fallback.floatYRatio.toDouble()).toFloat().coerceIn(0f, 1f)
      } else fallback.floatYRatio
      val autoHideMs = if (floatObj != null && floatObj.has("autoHideMs")) {
        floatObj.optLong("autoHideMs", fallback.floatAutoHideMs).coerceAtLeast(0L)
      } else fallback.floatAutoHideMs
      val idleAlpha = if (floatObj != null && floatObj.has("idleAlpha")) {
        floatObj.optDouble("idleAlpha", fallback.floatIdleAlpha.toDouble()).toFloat().coerceIn(0.1f, 1f)
      } else fallback.floatIdleAlpha
      val hudEnabled = if (floatObj != null && floatObj.has("hudEnabled")) {
        floatObj.optBoolean("hudEnabled", fallback.floatHudEnabled)
      } else fallback.floatHudEnabled
      val volumeKeyAction = floatObj?.optString("volumeKeyAction", "")?.trim()
        ?.ifEmpty { fallback.floatVolumeKeyAction } ?: fallback.floatVolumeKeyAction

      StandaloneConfig(
        projectName = projectName,
        projectVersion = version,
        versionCode = versionCode,
        description = description,
        appName = appName,
        initEntry = initEntry,
        mainEntry = mainEntry,
        uiEntry = uiEntry,
        preloadEntry = preloadEntry,
        launchMode = launchMode,
        preserveConfigPaths = preserveList.ifEmpty { fallback.preserveConfigPaths },
        splashAssetPath = splashAsset,
        floatIconAssetPath = floatIconAsset,
        floatDockSide = dockSide,
        floatYRatio = yRatio,
        floatAutoHideMs = autoHideMs,
        floatIdleAlpha = idleAlpha,
        floatHudEnabled = hudEnabled,
        floatVolumeKeyAction = volumeKeyAction,
        bytecode = buildObj?.optBoolean("bytecode", false) == true,
        encrypt = buildObj?.optBoolean("encrypt", false) == true,
      )
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to parse bundled package.json, falling back to BuildConfig", t)
      fallback
    }
  }

  fun decodeAssetBitmap(context: Context, relPath: String): Bitmap? {
    val clean = normalizeRel(relPath)
    if (clean.isEmpty()) return null
    return try {
      context.assets.open("$ASSET_ROOT/$clean").use { input ->
        BitmapFactory.decodeStream(input)
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to decode bundled image asset $clean: ${t.message}")
      null
    }
  }
}
