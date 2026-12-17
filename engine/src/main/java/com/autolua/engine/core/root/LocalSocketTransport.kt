package com.autolua.engine.core.root

import android.net.LocalSocket
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Framed binary IPC transport over Android Unix Domain Socket (LocalSocket).
 * Wire format: [4-byte big-endian uint32 payload length][payload bytes].
 */
class LocalSocketTransport(private val socket: LocalSocket) : Transporter {
  private val input = DataInputStream(BufferedInputStream(socket.inputStream, 64 * 1024))
  private val output = BufferedOutputStream(socket.outputStream, 64 * 1024)
  private val writeLock = Any()
  private val queue = LinkedBlockingQueue<ByteArray>()
  private val dispatchPool = Executors.newFixedThreadPool(2)
  private val stopped = AtomicBoolean(false)
  private val closeNotified = AtomicBoolean(false)

  @Volatile
  private var onMessage: ((ByteArray) -> Unit)? = null

  @Volatile
  private var onClose: (() -> Unit)? = null

  private val readThread = Thread(::readLoop, "AutoLua-UDS-Read").apply { isDaemon = true }
  private val writeThread = Thread(::writeLoop, "AutoLua-UDS-Write").apply { isDaemon = true }

  private fun notifyClosedOnce() {
    if (closeNotified.compareAndSet(false, true)) {
      onClose?.invoke()
    }
  }

  private fun writeFrameLocked(data: ByteArray) {
    val len = data.size
    output.write((len ushr 24) and 0xFF)
    output.write((len ushr 16) and 0xFF)
    output.write((len ushr 8) and 0xFF)
    output.write(len and 0xFF)
    output.write(data)
    output.flush()
  }

  private fun readFrame(): ByteArray? {
    val len = try {
      input.readInt()
    } catch (_: EOFException) {
      return null
    } catch (_: IOException) {
      return null
    }
    if (len < 0 || len > MAX_FRAME_BYTES) {
      return null
    }
    val buf = ByteArray(len)
    return try {
      if (len > 0) {
        input.readFully(buf)
      }
      buf
    } catch (_: IOException) {
      null
    }
  }

  private fun readLoop() {
    try {
      while (!stopped.get() && !Thread.currentThread().isInterrupted) {
        val data = readFrame() ?: break
        dispatchPool.execute {
          onMessage?.invoke(data)
        }
      }
    } catch (_: Throwable) {
      // ignore on shutdown
    } finally {
      notifyClosedOnce()
    }
  }

  private fun writeLoop() {
    try {
      while (!stopped.get() && !Thread.currentThread().isInterrupted) {
        val data = queue.take()
        synchronized(writeLock) {
          writeFrameLocked(data)
        }
      }
    } catch (_: InterruptedException) {
      // normal stop
    } catch (_: IOException) {
      notifyClosedOnce()
    } catch (_: Throwable) {
      notifyClosedOnce()
    }
  }

  override fun start() {
    readThread.start()
    writeThread.start()
  }

  override fun stop() {
    if (!stopped.compareAndSet(false, true)) return
    readThread.interrupt()
    writeThread.interrupt()
    runCatching { socket.shutdownInput() }
    runCatching { socket.shutdownOutput() }
    runCatching { socket.close() }
    dispatchPool.shutdownNow()
    notifyClosedOnce()
  }

  override fun send(data: ByteArray) {
    if (stopped.get()) return
    queue.offer(data)
  }

  override fun setOnMessage(callback: (data: ByteArray) -> Unit) {
    onMessage = callback
  }

  override fun setOnOtherMessage(callback: (data: ByteArray) -> Unit) {
    // Dedicated binary socket has no interleaved stderr text lines.
  }

  override fun setOnClose(callback: () -> Unit) {
    onClose = callback
  }

  override fun rawWrite(data: ByteArray) {
    synchronized(writeLock) {
      writeFrameLocked(data)
    }
  }

  override fun rawRead(): ByteArray? = readFrame()

  companion object {
    private const val MAX_FRAME_BYTES = 32 * 1024 * 1024
  }
}
