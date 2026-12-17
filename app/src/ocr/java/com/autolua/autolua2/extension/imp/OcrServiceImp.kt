package com.autolua.autolua2.extension.imp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import com.autolua.autolua2.extension.OcrService
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class OcrServiceImp private constructor() : OcrService {
  private var recognizer: TextRecognizer? = null
  private var appContext: Context? = null

  @SuppressLint("StaticFieldLeak")
  companion object {
    private const val TAG = "OcrServiceImp"
    val instance: OcrServiceImp by lazy { OcrServiceImp() }
  }

  @Synchronized
  fun init(context: Context) {
    appContext = context.applicationContext
    if (recognizer == null) {
      try {
        recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        Log.i(TAG, "ML Kit Chinese OCR initialized")
      } catch (e: Throwable) {
        Log.e(TAG, "Failed to initialize ML Kit Chinese OCR", e)
      }
    }
  }

  override fun isReady(): Boolean {
    return recognizer != null
  }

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
  ): String {
    if (recognizer == null) return "[]"
    val file = File(imagePath)
    if (!file.exists()) {
      Log.w(TAG, "OCR image file does not exist: $imagePath")
      return "[]"
    }
    val srcBmp = try {
      BitmapFactory.decodeFile(imagePath)
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to decode OCR image file: $imagePath", e)
      null
    }
    if (srcBmp == null) {
      Log.w(TAG, "Failed to decode OCR image: $imagePath")
      return "[]"
    }
    return recognizeBitmap(srcBmp, padPx, padR, padG, padB, imagePath)
  }

  override fun recognizeBytes(
    imageBytes: ByteArray,
    padPx: Int,
    padR: Int,
    padG: Int,
    padB: Int
  ): String {
    if (recognizer == null || imageBytes.isEmpty()) return "[]"
    val srcBmp = try {
      BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to decode OCR image bytes (${imageBytes.size}B)", e)
      null
    }
    if (srcBmp == null) {
      Log.w(TAG, "Failed to decode OCR image bytes (${imageBytes.size}B)")
      return "[]"
    }
    return recognizeBitmap(srcBmp, padPx, padR, padG, padB, "bytes:${imageBytes.size}")
  }

  private fun recognizeBitmap(
    srcBmp: Bitmap,
    padPx: Int,
    padR: Int,
    padG: Int,
    padB: Int,
    sourceLabel: String
  ): String {
    val rec = recognizer ?: run {
      srcBmp.recycle()
      return "[]"
    }
    var workBmp: Bitmap? = null
    return try {

      val pad = if (padPx > 0) padPx else 0
      workBmp = if (pad > 0) {
        val padded = Bitmap.createBitmap(
          srcBmp.width + pad * 2,
          srcBmp.height + pad * 2,
          Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(padded)
        canvas.drawColor(Color.rgb(padR.coerceIn(0, 255), padG.coerceIn(0, 255), padB.coerceIn(0, 255)))
        canvas.drawBitmap(srcBmp, pad.toFloat(), pad.toFloat(), null)
        padded
      } else {
        srcBmp
      }

      val inputImage = InputImage.fromBitmap(workBmp, 0)
      val result = Tasks.await(rec.process(inputImage), 15, TimeUnit.SECONDS)

      val arr = JSONArray()
      for (block in result.textBlocks) {
        for (line in block.lines) {
          val obj = JSONObject()
          val box = line.boundingBox
          val lx = if (box != null) (box.left - pad).coerceAtLeast(0) else 0
          val ly = if (box != null) (box.top - pad).coerceAtLeast(0) else 0
          val lw = box?.width()?.coerceAtLeast(1) ?: srcBmp.width
          val lh = box?.height()?.coerceAtLeast(1) ?: srcBmp.height
          obj.put("label", line.text)
          obj.put("x", lx)
          obj.put("y", ly)
          obj.put("w", lw)
          obj.put("h", lh)
          arr.put(obj)
        }
      }
      arr.toString()
    } catch (e: Throwable) {
      Log.e(TAG, "OCR recognition failed for $sourceLabel", e)
      "[]"
    } finally {
      if (workBmp != null && workBmp !== srcBmp) {
        workBmp.recycle()
      }
      srcBmp.recycle()
    }
  }

  override fun onRelease() {
    // Keep recognizer alive across script runs for fast startup.
  }
}
