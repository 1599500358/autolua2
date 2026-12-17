package com.autolua.autolua2.base

import android.content.Context
import android.content.Intent
import android.util.Log
import com.autolua.autolua2.activity.ProjectActivity
import com.immomo.mls.InitData
import com.immomo.mls.MLSBundleUtils
import java.io.File
import java.io.FileOutputStream
import java.util.HashMap

object ProjectUiHelper {
  const val EXTRA_LUA_MAIN_DIR = "LUA_MAIN_DIR"
  const val EXTRA_LUA_UI_INIT_DATA = "LUA_UI_INIT_DATA"
  const val EXTRA_JSON_UI_PATH = "JSON_UI_PATH"

  fun ensureTrailingSlash(path: String): String {
    return if (path.endsWith('/') || path.endsWith('\\')) path else path + File.separator
  }

  /**
   * Atomically writes [bytes] to [file] via a sibling temp file, unlinking an existing
   * non-writable file (e.g. left owned by `shell:0644` after `adb push`) when needed.
   */
  fun writeBytesReplacing(file: File, bytes: ByteArray) {
    val parent = file.parentFile
    if (parent != null && !parent.exists()) {
      parent.mkdirs()
    }
    val tmp = if (parent != null) File(parent, ".${file.name}.tmp") else null
    if (tmp != null) {
      try {
        if (tmp.exists()) tmp.delete()
        tmp.writeBytes(bytes)
        if (tmp.renameTo(file)) return
        if (file.exists() && file.delete() && tmp.renameTo(file)) return
      } catch (_: Throwable) {
        // Fall through to direct unlink + write
      } finally {
        if (tmp.exists()) tmp.delete()
      }
    }
    if (file.exists()) {
      file.delete()
    }
    file.writeBytes(bytes)
  }

  /**
   * Reclaims an existing file inside an app-owned directory if the current app UID cannot open it
   * for writing (for example `res/config.json` left as `shell:0644` by `adb push`), preserving its
   * existing content so MLN `io.open` / `File:syncWriteFile` will not hit `EACCES`.
   */
  fun ensureFileWritableByApp(file: File): Boolean {
    if (!file.isFile) return true
    val writable = try {
      FileOutputStream(file, true).use { true }
    } catch (_: Throwable) {
      false
    }
    if (writable) return true
    return try {
      val snapshot = file.readBytes()
      writeBytesReplacing(file, snapshot)
      Log.i("ProjectUiHelper", "Reclaimed non-writable file for app UID: ${file.absolutePath}")
      true
    } catch (t: Throwable) {
      Log.w("ProjectUiHelper", "Failed to reclaim non-writable file: ${file.absolutePath} (${t.message})")
      false
    }
  }

  private fun normalizeRel(rel: String, fallback: String): String {
    val clean = rel.replace('\\', '/').trim().removePrefix("./")
    return clean.ifEmpty { fallback }
  }

  fun resolveUiEntryFile(projectRootDir: String, uiEntry: String = AppBootstrapImpl.uiEntry): File {
    return File(projectRootDir, normalizeRel(uiEntry, "ui/main.lua"))
  }

  fun resolveJsonUiFile(projectRootDir: String, uiEntry: String = AppBootstrapImpl.uiEntry): File? {
    if (projectRootDir.isBlank()) return null
    val norm = normalizeRel(uiEntry, "ui/main.lua")
    if (norm.endsWith(".json", ignoreCase = true)) {
      val direct = File(projectRootDir, norm)
      if (direct.isFile) return direct
    }
    val luaEntry = File(projectRootDir, norm)
    if (!luaEntry.isFile) {
      val rootJson = File(projectRootDir, "ui.json")
      if (rootJson.isFile) return rootJson
      val uiJson = File(projectRootDir, "ui/ui.json")
      if (uiJson.isFile) return uiJson
    }
    return null
  }

  fun hasUiEntry(projectRootDir: String, uiEntry: String = AppBootstrapImpl.uiEntry): Boolean {
    return projectRootDir.isNotBlank() &&
      (resolveJsonUiFile(projectRootDir, uiEntry) != null || resolveUiEntryFile(projectRootDir, uiEntry).isFile)
  }

  fun createInitData(
    projectRootDir: String,
    uiEntry: String = AppBootstrapImpl.uiEntry,
    preloadEntry: String = AppBootstrapImpl.preloadEntry
  ): InitData {
    val root = ensureTrailingSlash(projectRootDir)
    val entryFile = resolveUiEntryFile(root, uiEntry)
    val uiDir = ensureTrailingSlash(entryFile.parentFile?.absolutePath ?: "${root}ui")
    val resDir = "${root}res/"
    val initData = InitData(entryFile.absolutePath)
    initData.rootPath = uiDir
    val preloadFile = File(root, normalizeRel(preloadEntry, "ui/init.lua"))
    if (preloadFile.isFile && preloadFile.absolutePath != entryFile.absolutePath) {
      initData.preloadScripts = arrayOf(preloadFile.absolutePath)
    }
    val map = HashMap<String, String>()
    map["ROOT_DIR"] = uiDir
    map["RESOURCE_DIR"] = resDir
    initData.extras = map
    return initData
  }

  fun buildProjectActivityIntent(
    context: Context,
    projectRootDir: String,
    updateConfigure: Boolean = true,
    uiEntry: String = AppBootstrapImpl.uiEntry,
    preloadEntry: String = AppBootstrapImpl.preloadEntry
  ): Intent {
    val root = ensureTrailingSlash(projectRootDir)
    if (updateConfigure) {
      Configure.setLocal(root)
    }
    val jsonUi = resolveJsonUiFile(root, uiEntry)
    if (jsonUi != null) {
      return Intent(context, ProjectActivity::class.java).apply {
        putExtra(EXTRA_JSON_UI_PATH, jsonUi.absolutePath)
        putExtra(EXTRA_LUA_MAIN_DIR, root)
      }
    }
    val initData = createInitData(root, uiEntry, preloadEntry)
    return Intent(context, ProjectActivity::class.java).apply {
      putExtras(MLSBundleUtils.createBundle(initData))
      putExtra(EXTRA_LUA_UI_INIT_DATA, initData)
      putExtra(EXTRA_LUA_MAIN_DIR, root)
    }
  }
}
