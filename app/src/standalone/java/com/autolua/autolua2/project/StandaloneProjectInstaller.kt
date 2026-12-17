package com.autolua.autolua2.project

import android.content.Context
import android.util.Log
import com.autolua.autolua2.BuildConfig
import com.autolua.autolua2.base.ProjectUiHelper
import java.io.File

/**
 * Dual-mode standalone project installer:
 * - standaloneDebug: external app files dir (`files/standalone/<name>`) for ADB hot-push & config pull.
 * - standaloneRelease: private internal `context.filesDir/project` with manifest-based stale cleanup.
 */
object StandaloneProjectInstaller {
  private const val TAG = "StandaloneInstaller"
  private const val ASSET_ROOT = "standalone_project"
  private const val STAMP_FILE = "standalone_build_stamp.txt"
  private const val MANIFEST_FILE = "standalone_manifest.txt"

  val isPrivateStorage: Boolean
    get() = !BuildConfig.DEBUG

  fun getProjectDir(context: Context): File {
    if (isPrivateStorage) {
      return File(context.filesDir, "project")
    }
    val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
    val rawName = StandaloneRuntimeConfig.get(context).projectName.ifBlank { "standalone" }
    val safeName = rawName.replace(Regex("[/\\\\:*?\"<>|]+"), "_").trim().ifBlank { "standalone" }
    return File(baseDir, "standalone/$safeName")
  }

  private fun preserveRules(context: Context): List<String> {
    val rules = StandaloneRuntimeConfig.get(context).preserveConfigPaths
      .map { it.replace('\\', '/').trim().removePrefix("./") }
      .filter { it.isNotEmpty() }
    return if (rules.isNotEmpty()) rules else listOf("res/config.json")
  }

  private fun isPreserved(relPath: String, rules: List<String>): Boolean {
    val norm = relPath.replace('\\', '/').trim().removePrefix("./")
    return rules.any { rule ->
      if (rule.endsWith("/")) {
        norm.startsWith(rule)
      } else {
        norm == rule || norm.startsWith("$rule/")
      }
    }
  }

  private fun pruneEmptyParents(start: File?, stopExclusive: File) {
    val stopPath = stopExclusive.canonicalPath
    var cur = start
    while (cur != null && cur.canonicalPath != stopPath) {
      val children = cur.list()
      if (children == null || children.isNotEmpty()) break
      cur.delete()
      cur = cur.parentFile
    }
  }

  @Synchronized
  fun ensureInstalled(context: Context): String {
    val targetDir = getProjectDir(context)
    val assets = context.assets
    val bundledStamp = try {
      assets.open("$ASSET_ROOT/$STAMP_FILE").bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read bundled build stamp", e)
      ""
    }

    val mainEntry = StandaloneRuntimeConfig.get(context).mainEntry.ifBlank { "src/main.lua" }
    val localStampFile = File(targetDir, STAMP_FILE)
    val localStamp = if (localStampFile.isFile) localStampFile.readText(Charsets.UTF_8).trim() else ""
    val hasEntry = File(targetDir, mainEntry).isFile

    if (bundledStamp.isNotEmpty() && bundledStamp == localStamp && hasEntry) {
      Log.i(TAG, "Standalone project up-to-date at ${targetDir.absolutePath} (private=$isPrivateStorage)")
      return ProjectUiHelper.ensureTrailingSlash(targetDir.absolutePath)
    }

    val rules = preserveRules(context)
    val localManifestFile = File(targetDir, MANIFEST_FILE)
    val previousManifest = if (localManifestFile.isFile) {
      localManifestFile.readLines(Charsets.UTF_8)
        .map { it.replace('\\', '/').trim().removePrefix("./") }
        .filter { it.isNotEmpty() }
    } else {
      emptyList()
    }

    val newManifest = assets.open("$ASSET_ROOT/$MANIFEST_FILE").bufferedReader(Charsets.UTF_8).use { reader ->
      reader.readLines()
        .map { it.replace('\\', '/').trim().removePrefix("./") }
        .filter { it.isNotEmpty() && !it.contains("..") }
    }
    val newSet = newManifest.toHashSet()

    Log.i(TAG, "Installing standalone project to ${targetDir.absolutePath} (private=$isPrivateStorage, stamp=${bundledStamp.take(12)}, files=${newManifest.size})")
    targetDir.mkdirs()

    if (previousManifest.isNotEmpty()) {
      for (oldRel in previousManifest) {
        if (oldRel !in newSet && !isPreserved(oldRel, rules)) {
          val oldFile = File(targetDir, oldRel)
          if (oldFile.exists()) {
            oldFile.delete()
            pruneEmptyParents(oldFile.parentFile, targetDir)
          }
        }
      }
    } else {
      // Legacy first upgrade without saved manifest: clean code/UI dirs, preserve res/
      File(targetDir, "src").deleteRecursively()
      File(targetDir, "ui").deleteRecursively()
    }

    val canonicalRoot = targetDir.canonicalPath + File.separator
    for (relPath in newManifest) {
      val outFile = File(targetDir, relPath)
      if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
        Log.w(TAG, "Skipping unsafe path in manifest: $relPath")
        continue
      }
      if (isPreserved(relPath, rules) && outFile.isFile) {
        Log.i(TAG, "Preserving user file: $relPath")
        continue
      }
      outFile.parentFile?.mkdirs()
      // Unlink existing file first so overwriting an adb-pushed (shell-owned) file cannot hit EACCES.
      if (outFile.exists()) {
        outFile.delete()
      }
      assets.open("$ASSET_ROOT/$relPath").use { input ->
        outFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
    }

    if (localManifestFile.exists()) localManifestFile.delete()
    localManifestFile.writeText(newManifest.joinToString("\n"), Charsets.UTF_8)
    if (bundledStamp.isNotEmpty()) {
      if (localStampFile.exists()) localStampFile.delete()
      localStampFile.writeText(bundledStamp, Charsets.UTF_8)
    }
    return ProjectUiHelper.ensureTrailingSlash(targetDir.absolutePath)
  }
}
