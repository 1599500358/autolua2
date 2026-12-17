package com.autolua.autolua2.view.imp

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object ScriptLogStore {
  private const val TAG = "ScriptLogStore"
  private const val MAX_ENTRIES = 500
  private const val MAX_FILE_BYTES = 2L * 1024L * 1024L

  data class Entry(
    val timestampMs: Long,
    val level: Int, // 0=D, 1=I, 2=W, 3=E
    val source: String,
    val line: Int,
    val message: String
  )

  private val entries = ArrayDeque<Entry>(MAX_ENTRIES)
  private val appendListeners = CopyOnWriteArrayList<(Entry) -> Unit>()
  private val clearListeners = CopyOnWriteArrayList<() -> Unit>()
  private val errorCounter = AtomicInteger(0)
  private val fileExecutor = Executors.newSingleThreadExecutor()
  @Volatile
  private var logFile: File? = null

  private val timeFormat = ThreadLocal.withInitial {
    SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
  }
  private val shortTimeFormat = ThreadLocal.withInitial {
    SimpleDateFormat("HH:mm:ss", Locale.getDefault())
  }

  val unreadErrorCount: Int
    get() = errorCounter.get()

  fun init(context: Context) {
    try {
      val dir = File(context.applicationContext.filesDir, "logs")
      if (!dir.exists()) dir.mkdirs()
      logFile = File(dir, "script.log")
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to init log file", e)
    }
  }

  fun append(level: Int, source: String, line: Int, message: String) {
    val cleanSource = source.removePrefix("@").substringAfterLast('/')
    val entry = Entry(System.currentTimeMillis(), level, cleanSource, line, message)
    synchronized(entries) {
      if (entries.size >= MAX_ENTRIES) {
        entries.removeFirst()
      }
      entries.addLast(entry)
    }
    if (level >= 3) {
      errorCounter.incrementAndGet()
    }
    for (listener in appendListeners) {
      try {
        listener(entry)
      } catch (_: Throwable) {
      }
    }
    val target = logFile
    if (target != null) {
      fileExecutor.execute {
        writeToFile(target, entry)
      }
    }
  }

  private fun writeToFile(file: File, entry: Entry) {
    try {
      if (file.exists() && file.length() >= MAX_FILE_BYTES) {
        val backup = File(file.parentFile, "script.log.1")
        if (backup.exists()) backup.delete()
        file.renameTo(backup)
      }
      val ts = timeFormat.get()?.format(Date(entry.timestampMs)) ?: ""
      val lvl = levelTag(entry.level)
      val loc = if (entry.source.isNotEmpty() && entry.line > 0) " (${entry.source}:${entry.line})" else ""
      val row = "$ts [$lvl]$loc ${entry.message}\n"
      FileOutputStream(file, true).use { it.write(row.toByteArray(Charsets.UTF_8)) }
    } catch (_: Throwable) {
    }
  }

  fun snapshot(): List<Entry> {
    synchronized(entries) {
      return entries.toList()
    }
  }

  fun clear() {
    synchronized(entries) {
      entries.clear()
    }
    errorCounter.set(0)
    for (listener in clearListeners) {
      try {
        listener()
      } catch (_: Throwable) {
      }
    }
  }

  fun resetUnreadErrors() {
    errorCounter.set(0)
  }

  fun addAppendListener(listener: (Entry) -> Unit) {
    appendListeners.addIfAbsent(listener)
  }

  fun removeAppendListener(listener: (Entry) -> Unit) {
    appendListeners.remove(listener)
  }

  fun addClearListener(listener: () -> Unit) {
    clearListeners.addIfAbsent(listener)
  }

  fun removeClearListener(listener: () -> Unit) {
    clearListeners.remove(listener)
  }

  fun levelTag(level: Int): String = when (level) {
    0 -> "D"
    2 -> "W"
    3 -> "E"
    else -> "I"
  }

  fun formatShortTime(ts: Long): String = shortTimeFormat.get()?.format(Date(ts)) ?: ""

  fun exportAllText(): String {
    val sb = StringBuilder()
    for (e in snapshot()) {
      val ts = timeFormat.get()?.format(Date(e.timestampMs)) ?: ""
      val loc = if (e.source.isNotEmpty() && e.line > 0) " (${e.source}:${e.line})" else ""
      sb.append(ts).append(" [").append(levelTag(e.level)).append(']').append(loc).append(' ').append(e.message).append('\n')
    }
    return sb.toString()
  }
}
