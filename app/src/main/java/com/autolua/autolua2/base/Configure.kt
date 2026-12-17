package com.autolua.autolua2.base

import java.io.File

sealed class ProjectSource {
  object Unset : ProjectSource()
  data class LocalBundled(val dir: String) : ProjectSource()
  data class RemoteDebug(val baseUrl: String) : ProjectSource()
}

object Configure {
  @Volatile
  var source: ProjectSource = ProjectSource.Unset
    private set

  fun setLocal(dir: String) {
    val trimmed = dir.trim()
    source = if (trimmed.isEmpty()) ProjectSource.Unset else ProjectSource.LocalBundled(ensureTrailingSlash(trimmed, File.separatorChar))
  }

  fun setRemote(baseUrl: String) {
    val trimmed = baseUrl.trim()
    source = if (trimmed.isEmpty()) ProjectSource.Unset else ProjectSource.RemoteDebug(ensureTrailingSlash(trimmed, '/'))
  }

  fun clear() {
    source = ProjectSource.Unset
  }

  val isRemote: Boolean
    get() = source is ProjectSource.RemoteDebug

  val localRootDir: String?
    get() = (source as? ProjectSource.LocalBundled)?.dir

  val remoteBaseUrl: String?
    get() = (source as? ProjectSource.RemoteDebug)?.baseUrl

  val rootDir: String
    get() = when (val s = source) {
      is ProjectSource.LocalBundled -> s.dir
      is ProjectSource.RemoteDebug -> s.baseUrl
      ProjectSource.Unset -> ""
    }

  val uiDir: String
    get() = if (rootDir.isEmpty()) "" else rootDir + "ui/"

  val backendDir: String
    get() = if (rootDir.isEmpty()) "" else rootDir + "src/"

  val resDir: String
    get() = if (rootDir.isEmpty()) "" else rootDir + "res/"

  private fun ensureTrailingSlash(path: String, sep: Char): String {
    return if (path.endsWith('/') || path.endsWith('\\')) path else path + sep
  }
}
