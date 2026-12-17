package com.autolua.engine.extension.display

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds an active MediaProjection instance granted by the user for non-root screen capture.
 */
object MediaProjectionHolder {
  private val ref = AtomicReference<MediaProjection?>(null)

  fun set(projection: MediaProjection?) {
    val prev = ref.getAndSet(projection)
    if (prev != null && prev !== projection) {
      runCatching { prev.stop() }
    }
  }

  fun get(): MediaProjection? = ref.get()

  fun clear() = set(null)
}

/**
 * Non-root Display implementation backed by Android MediaProjection + ImageReader.
 */
class MediaProjectionDisplay(
  context: Context,
  private val projection: MediaProjection
) : Display {
  private val appContext = context.applicationContext
  private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private val metrics = readRealMetrics()
  private val baseW: Int = metrics.widthPixels
  private val baseH: Int = metrics.heightPixels
  private val baseDpi: Int = metrics.densityDpi.coerceAtLeast(160)
  private val baseDir: Int = if (baseW > baseH) DisplayImplement.LEVEL else DisplayImplement.VERTICAL

  private val imageMutex = Object()
  private val destroyed = AtomicBoolean(false)
  private val handlerThread = HandlerThread("AutoLua-MPDisplay").apply { start() }
  private val handler = Handler(handlerThread.looper)

  private var recordDir = baseDir
  private var curW = baseW
  private var curH = baseH
  private var imageReader: ImageReader? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var nowImage: Image? = null

  private fun readRealMetrics(): DisplayMetrics {
    val dm = DisplayMetrics()
    @Suppress("DEPRECATION")
    windowManager.defaultDisplay?.getRealMetrics(dm)
    if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
      val sys = appContext.resources.displayMetrics
      dm.setTo(sys)
    }
    return dm
  }

  @SuppressLint("WrongConstant")
  @Synchronized
  override fun initialize(width: Int, height: Int): Boolean {
    if (destroyed.get()) return false
    recordDir = direction
    val dm = readRealMetrics()
    curW = if (width > 0) width else dm.widthPixels
    curH = if (height > 0) height else dm.heightPixels
    synchronized(imageMutex) {
      nowImage?.close()
      nowImage = null
    }
    virtualDisplay?.release()
    virtualDisplay = null
    imageReader?.close()
    val reader = ImageReader.newInstance(curW, curH, PixelFormat.RGBA_8888, 3)
    reader.setOnImageAvailableListener({
      synchronized(imageMutex) {
        imageMutex.notifyAll()
      }
    }, handler)
    imageReader = reader
    virtualDisplay = projection.createVirtualDisplay(
      "AutoLua2Capture",
      curW,
      curH,
      baseDpi,
      DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
      reader.surface,
      null,
      handler
    )
    update()
    return true
  }

  override fun getBaseWidth(): Int = baseW
  override fun getBaseHeight(): Int = baseH
  override fun getBaseDirection(): Int = baseDir
  override fun getBaseDensity(): Int = baseDpi

  override fun getRotation(): Int {
    @Suppress("DEPRECATION")
    return windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
  }

  override fun getDirection(): Int {
    return if (rotation % 2 == 0) baseDir else -baseDir
  }

  override fun isChangeDirection(): Boolean = direction != recordDir

  override fun update() {
    if (virtualDisplay == null) {
      initialize(0, 0)
    }
    val reader = imageReader ?: return
    synchronized(imageMutex) {
      val latest = reader.acquireLatestImage()
      if (latest != null) {
        nowImage?.close()
        nowImage = latest
      } else if (nowImage == null) {
        var attempts = 0
        while (attempts < 3 && nowImage == null && !destroyed.get()) {
          imageMutex.wait(1500)
          nowImage = reader.acquireLatestImage()
          attempts++
        }
      }
    }
  }

  override fun getDisplayBuffer(): ByteBuffer {
    if (nowImage == null) update()
    return nowImage!!.planes[0].buffer
  }

  override fun getWidth(): Int = curW
  override fun getHeight(): Int = curH

  override fun getRowStride(): Int {
    if (nowImage == null) update()
    return nowImage!!.planes[0].rowStride
  }

  override fun getPixelStride(): Int {
    if (nowImage == null) update()
    return nowImage!!.planes[0].pixelStride
  }

  override fun destroy() {
    if (destroyed.compareAndSet(false, true)) {
      synchronized(imageMutex) {
        nowImage?.close()
        nowImage = null
        imageMutex.notifyAll()
      }
      runCatching { virtualDisplay?.release() }
      virtualDisplay = null
      runCatching { imageReader?.close() }
      imageReader = null
      handlerThread.quitSafely()
    }
  }
}
