package com.autolua.autolua2.extension.imp

import android.annotation.SuppressLint
import android.content.Context
import com.autolua.autolua2.extension.OcrService

/**
 * No-op OCR service compiled into standalone builds when `includeOcr` is false.
 */
class OcrServiceImp private constructor() : OcrService {
  private var appContext: Context? = null

  @SuppressLint("StaticFieldLeak")
  companion object {
    val instance: OcrServiceImp by lazy { OcrServiceImp() }
  }

  fun init(context: Context) {
    appContext = context.applicationContext
  }

  override fun isReady(): Boolean = false

  override fun getCacheDir(): String {
    val dir = appContext?.cacheDir ?: return ""
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return dir.absolutePath
  }

  override fun recognizeFile(
    imagePath: String,
    padPx: Int,
    padR: Int,
    padG: Int,
    padB: Int
  ): String = "[]"

  override fun recognizeBytes(
    imageBytes: ByteArray,
    padPx: Int,
    padR: Int,
    padG: Int,
    padB: Int
  ): String = "[]"

  override fun onRelease() {
    // No resources to release.
  }
}
