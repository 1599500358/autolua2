package com.autolua.autolua2.extension

import com.autolua.engine.base.Releasable

interface OcrService : Releasable {
  fun isReady(): Boolean
  fun getCacheDir(): String
  fun recognizeFile(imagePath: String, padPx: Int, padR: Int, padG: Int, padB: Int): String
  fun recognizeBytes(imageBytes: ByteArray, padPx: Int, padR: Int, padG: Int, padB: Int): String
}
