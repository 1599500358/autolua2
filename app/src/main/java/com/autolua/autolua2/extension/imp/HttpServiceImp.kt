package com.autolua.autolua2.extension.imp

import android.util.Log
import com.autolua.autolua2.extension.HttpService
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class HttpServiceImp private constructor() : HttpService {
  companion object {
    private const val TAG = "HttpServiceImp"
    val instance: HttpServiceImp by lazy { HttpServiceImp() }
  }

  private fun executeRequest(
    method: String,
    urlStr: String,
    body: String?,
    timeoutSec: Int,
    headers: String
  ): Array<String> {
    var conn: HttpURLConnection? = null
    return try {
      val url = URL(urlStr)
      conn = (url.openConnection() as HttpURLConnection).apply {
        val timeoutMs = (if (timeoutSec > 0) timeoutSec else 30) * 1000
        connectTimeout = timeoutMs
        readTimeout = timeoutMs
        requestMethod = method
        instanceFollowRedirects = true
        doInput = true
      }

      var hasContentType = false
      if (headers.isNotBlank()) {
        val lines = headers.split("\r\n", "\n")
        for (line in lines) {
          val idx = line.indexOf(':')
          if (idx > 0) {
            val k = line.substring(0, idx).trim()
            val v = line.substring(idx + 1).trim()
            if (k.isNotEmpty()) {
              if (k.equals("Content-Type", ignoreCase = true)) {
                hasContentType = true
              }
              conn.setRequestProperty(k, v)
            }
          }
        }
      }

      if (method == "POST") {
        conn.doOutput = true
        if (!hasContentType) {
          conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        val bytes = (body ?: "").toByteArray(Charsets.UTF_8)
        conn.outputStream.use { os ->
          os.write(bytes)
          os.flush()
        }
      }

      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else conn.errorStream
      val respText = if (stream != null) {
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
      } else {
        ""
      }
      arrayOf(respText, code.toString())
    } catch (e: Exception) {
      Log.e(TAG, "HTTP $method failed for $urlStr", e)
      arrayOf("ERROR: ${e.message ?: e.javaClass.simpleName}", "-1")
    } finally {
      conn?.disconnect()
    }
  }

  override fun get(url: String, timeoutSec: Int, headers: String): Array<String> {
    return executeRequest("GET", url, null, timeoutSec, headers)
  }

  override fun post(url: String, body: String, timeoutSec: Int, headers: String): Array<String> {
    return executeRequest("POST", url, body, timeoutSec, headers)
  }

  override fun onRelease() {
    // Stateless service; nothing to release per script run.
  }
}
