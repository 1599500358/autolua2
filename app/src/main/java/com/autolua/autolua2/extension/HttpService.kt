package com.autolua.autolua2.extension

import com.autolua.engine.base.Releasable

interface HttpService : Releasable {
  fun get(url: String, timeoutSec: Int, headers: String): Array<String>
  fun post(url: String, body: String, timeoutSec: Int, headers: String): Array<String>
}
