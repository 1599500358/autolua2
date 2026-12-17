package com.autolua.engine.core.backend

import com.autolua.engine.core.root.RootProcessStarter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendStrategiesTest {
  @Test
  fun executionModeParsesCaseInsensitively() {
    assertEquals(ExecutionMode.ROOT, ExecutionMode.fromId("root"))
    assertEquals(ExecutionMode.ADB_SHELL, ExecutionMode.fromId("ADB_SHELL"))
    assertEquals(ExecutionMode.SHIZUKU, ExecutionMode.fromId("Shizuku"))
    assertEquals(ExecutionMode.ACCESSIBILITY, ExecutionMode.fromId("accessibility"))
    assertEquals(ExecutionMode.AUTO, ExecutionMode.fromId("unknown"))
    assertEquals(ExecutionMode.AUTO, ExecutionMode.fromId(null))
  }

  @Test
  fun adbShellCommandIncludesLibAndSocketArgs() {
    val cmd = RootProcessStarter.buildAdbShellCommand(
      "/data/app/base.apk",
      "/data/app/lib/arm64",
      "autolua2_shell_test"
    )
    assertTrue(cmd.contains("LD_LIBRARY_PATH=\"/data/app/lib/arm64\""))
    assertTrue(cmd.contains("CLASSPATH=\"/data/app/base.apk\""))
    assertTrue(cmd.contains("/system/bin/app_process64"))
    assertTrue(cmd.contains("--socket=autolua2_shell_test"))
    assertTrue(cmd.contains("--socket-only"))
  }
}
