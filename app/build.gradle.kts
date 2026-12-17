import com.google.protobuf.gradle.proto
import de.undercouch.gradle.tasks.download.Download
import groovy.json.JsonSlurper
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.jetbrains.kotlin.android)
  alias(libs.plugins.kotlin.kapt)
  id("com.google.protobuf")
  id("de.undercouch.download") version "4.1.2"
}

val mlnVersion = "1.0.0"

val mlnAarUrl = "https://github.com/lizhizhuanshu/MLNlite/releases/download/v${mlnVersion}/MLN_Lite_dev_${mlnVersion}.zip"
tasks.register<Download>("downloadMLN") {
  description = "Downloads the MLN Lite aar file."
  group = "customTasks"
  val zipFile = layout.buildDirectory.file("mln${mlnVersion}.zip")
  src(mlnAarUrl)
  dest(zipFile)
  overwrite(false)
  onlyIfModified(true)
}

tasks.register<Copy>("installMLN") {
  dependsOn("downloadMLN")
  group = "customTasks"
  description = "Unzips the MLN Lite aar."
  val zipFile = layout.buildDirectory.file("mln${mlnVersion}.zip")
  val installDir = layout.projectDirectory.dir("libs/${mlnVersion}")
  from(zipTree(zipFile))
  into(installDir)
  doFirst {
    mkdir(installDir)
  }
}

tasks.named("preBuild").configure {
  dependsOn("installMLN")
}

// ==================== 单项目独立打包模式配置（§4.1 统一 package.json Schema） ====================
val standaloneProps = Properties().apply {
  val f = file("standalone.properties")
  if (f.exists()) {
    f.inputStream().bufferedReader(Charsets.UTF_8).use { load(it) }
  }
}

fun readStandaloneOpt(key: String, default: String = ""): String {
  val fromGradle = providers.gradleProperty(key).orNull
  if (!fromGradle.isNullOrBlank()) return fromGradle.trim()
  val fromFile = standaloneProps.getProperty(key)
  if (!fromFile.isNullOrBlank()) return fromFile.trim()
  return default
}

fun hasStandaloneOpt(key: String): Boolean {
  return !providers.gradleProperty(key).orNull.isNullOrBlank() ||
    !standaloneProps.getProperty(key).isNullOrBlank()
}

fun escapeBuildConfigString(value: String): String {
  return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")
}

fun sanitizeIdSegment(raw: String): String {
  val cleaned = raw.lowercase().replace(Regex("[^a-z0-9_]"), "_").replace(Regex("_+"), "_").trim('_')
  if (cleaned.isEmpty()) return "app"
  return if (cleaned[0] in '0'..'9') "p_$cleaned" else cleaned
}

fun sanitizeFileName(raw: String): String {
  val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_')
  return cleaned.ifEmpty { "standalone" }
}

fun normalizeRelPath(raw: String): String {
  return raw.replace('\\', '/').trim().removePrefix("./")
}

fun safeImageExt(path: String): String {
  val lower = path.lowercase()
  return when {
    lower.endsWith(".png") -> "png"
    lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "jpg"
    lower.endsWith(".webp") -> "webp"
    else -> "png"
  }
}

val standaloneProjectArg = readStandaloneOpt("standaloneProject")
val standaloneSourceFile: File? = if (standaloneProjectArg.isNotEmpty()) {
  val candidate = File(standaloneProjectArg)
  if (candidate.isAbsolute) candidate else File(rootProject.projectDir, standaloneProjectArg)
} else null

fun resolveBrandAssetBytes(pathSpec: String): Pair<String, ByteArray>? {
  val trimmed = pathSpec.trim()
  if (trimmed.isEmpty()) return null
  val direct = File(trimmed)
  if (direct.isAbsolute && direct.isFile) {
    return safeImageExt(direct.name) to direct.readBytes()
  }
  val rel = normalizeRelPath(trimmed)
  if (rel.contains("..")) return null
  val src = standaloneSourceFile ?: return null
  if (src.isDirectory) {
    val f = File(src, rel)
    if (f.isFile) return safeImageExt(f.name) to f.readBytes()
  } else if (src.isFile && src.name.endsWith(".zip", ignoreCase = true)) {
    ZipFile(src, Charsets.UTF_8).use { zip ->
      val entry = zip.getEntry(rel)
      if (entry != null && !entry.isDirectory) {
        return safeImageExt(rel) to zip.getInputStream(entry).use { it.readBytes() }
      }
    }
  }
  return null
}

fun brandAssetExists(pathSpec: String): Boolean {
  val trimmed = pathSpec.trim()
  if (trimmed.isEmpty()) return false
  val direct = File(trimmed)
  if (direct.isAbsolute) return direct.isFile
  val rel = normalizeRelPath(trimmed)
  if (rel.contains("..")) return false
  val src = standaloneSourceFile ?: return false
  return if (src.isDirectory) {
    File(src, rel).isFile
  } else if (src.isFile && src.name.endsWith(".zip", ignoreCase = true)) {
    try {
      ZipFile(src, Charsets.UTF_8).use { zip ->
        val e = zip.getEntry(rel)
        e != null && !e.isDirectory
      }
    } catch (_: Exception) {
      false
    }
  } else false
}

@Suppress("UNCHECKED_CAST")
val standalonePkgMeta: Map<String, Any?> = run {
  val src = standaloneSourceFile
  if (src == null || !src.exists()) {
    emptyMap()
  } else {
    try {
      val jsonText = if (src.isDirectory) {
        val pkgFile = File(src, "package.json")
        if (pkgFile.exists()) pkgFile.readText(Charsets.UTF_8) else null
      } else if (src.isFile && src.name.endsWith(".zip", ignoreCase = true)) {
        ZipFile(src, Charsets.UTF_8).use { zip ->
          val entry = zip.getEntry("package.json")
          if (entry != null) zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText() else null
        }
      } else null
      if (jsonText != null) (JsonSlurper().parseText(jsonText) as? Map<String, Any?>) ?: emptyMap() else emptyMap()
    } catch (_: Exception) {
      emptyMap()
    }
  }
}

@Suppress("UNCHECKED_CAST")
val standaloneAndroidMeta = (standalonePkgMeta["android"] as? Map<String, Any?>) ?: emptyMap()
@Suppress("UNCHECKED_CAST")
val standaloneFloatMeta = (standalonePkgMeta["float"] as? Map<String, Any?>) ?: emptyMap()
@Suppress("UNCHECKED_CAST")
val standaloneBuildMeta = (standalonePkgMeta["build"] as? Map<String, Any?>) ?: emptyMap()

val standaloneProjectName = (standalonePkgMeta["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "standalone"
val standaloneProjectVersion = (standalonePkgMeta["version"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "1.0.0"
val standaloneProjectDescription = (standalonePkgMeta["description"] as? String)?.trim() ?: ""

val standaloneInitEntry = normalizeRelPath(
  readStandaloneOpt(
    "standaloneInitEntry",
    if (standalonePkgMeta.containsKey("initEntry")) {
      (standalonePkgMeta["initEntry"] as? String)?.trim() ?: ""
    } else {
      "src/init.lua"
    }
  )
)
val standaloneMainEntry = normalizeRelPath(
  readStandaloneOpt(
    "standaloneMainEntry",
    (standalonePkgMeta["mainEntry"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "src/main.lua"
  )
)
val standaloneUiEntry = normalizeRelPath(
  readStandaloneOpt(
    "standaloneUiEntry",
    (standalonePkgMeta["uiEntry"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "ui/main.lua"
  )
)
val standalonePreloadEntry = normalizeRelPath(
  readStandaloneOpt(
    "standalonePreloadEntry",
    (standalonePkgMeta["preloadEntry"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "ui/init.lua"
  )
)

val metaAppName = (standaloneAndroidMeta["appName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
val metaAppId = (standaloneAndroidMeta["applicationId"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
val metaVersionCode = (standaloneAndroidMeta["versionCode"] as? Number)?.toInt()?.coerceAtLeast(1)

val standaloneAppName = readStandaloneOpt("standaloneAppName", metaAppName ?: standaloneProjectName)
val standaloneAppId = readStandaloneOpt(
  "standaloneAppId",
  metaAppId ?: "com.autolua.standalone.${sanitizeIdSegment(standaloneProjectName)}"
)
val standaloneVersionName = readStandaloneOpt("standaloneVersionName", standaloneProjectVersion)
val standaloneVersionCode = readStandaloneOpt("standaloneVersionCode", (metaVersionCode ?: 1).toString())
  .toIntOrNull()?.coerceAtLeast(1) ?: 1

val standaloneLaunchMode: String = run {
  val explicitMode = readStandaloneOpt("standaloneLaunchMode")
  if (explicitMode.isNotEmpty()) {
    explicitMode
  } else if (hasStandaloneOpt("standaloneAutoRun") || hasStandaloneOpt("standaloneShowUi")) {
    val autoRun = readStandaloneOpt("standaloneAutoRun", "true").equals("true", ignoreCase = true)
    val showUi = readStandaloneOpt("standaloneShowUi", "false").equals("true", ignoreCase = true)
    when {
      showUi && autoRun -> "showUiAndRun"
      showUi && !autoRun -> "showUiThenRun"
      !showUi && autoRun -> "runDirectly"
      else -> "showUiThenRun"
    }
  } else {
    (standaloneAndroidMeta["launchMode"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "runDirectly"
  }
}

val standalonePreservePaths: List<String> = run {
  val fromOpt = readStandaloneOpt("standalonePreservePaths")
  if (fromOpt.isNotEmpty()) {
    fromOpt.split(",").map { normalizeRelPath(it) }.filter { it.isNotEmpty() }
  } else {
    val fromMeta = (standaloneAndroidMeta["preserveConfigPaths"] as? List<*>)
      ?.mapNotNull { (it as? String)?.let { s -> normalizeRelPath(s) }?.takeIf { s -> s.isNotEmpty() } }
    if (!fromMeta.isNullOrEmpty()) fromMeta else listOf("res/config.json")
  }
}

val standaloneAbisArg = readStandaloneOpt("standaloneAbis")
val standaloneAbis = if (standaloneAbisArg.isNotEmpty()) {
  standaloneAbisArg.split(",").map { it.trim() }.filter { it.isNotEmpty() }
} else {
  (standaloneAndroidMeta["abis"] as? List<*>)
    ?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
    ?: emptyList()
}

val standaloneIncludeOcrArg = readStandaloneOpt("standaloneIncludeOcr")
val standaloneIncludeOcr = when {
  standaloneIncludeOcrArg.isNotEmpty() -> standaloneIncludeOcrArg.equals("true", ignoreCase = true)
  standaloneAndroidMeta["includeOcr"] is Boolean -> standaloneAndroidMeta["includeOcr"] as Boolean
  else -> false
}

val standaloneBytecodeArg = readStandaloneOpt("standaloneBytecode")
val standaloneBytecode = when {
  standaloneBytecodeArg.isNotEmpty() -> standaloneBytecodeArg.equals("true", ignoreCase = true)
  standaloneBuildMeta["bytecode"] is Boolean -> standaloneBuildMeta["bytecode"] as Boolean
  else -> false
}

val standaloneEncryptArg = readStandaloneOpt("standaloneEncrypt")
val standaloneEncrypt = when {
  standaloneEncryptArg.isNotEmpty() -> standaloneEncryptArg.equals("true", ignoreCase = true)
  standaloneBuildMeta["encrypt"] is Boolean -> standaloneBuildMeta["encrypt"] as Boolean
  else -> false
}

val standaloneLuacPath = readStandaloneOpt("luacPath")

fun rotl32Al2(v: Int, c: Int): Int = (v shl c) or (v ushr (32 - c))

fun loadLe32Al2(b: ByteArray, off: Int): Int =
  (b[off].toInt() and 0xFF) or
    ((b[off + 1].toInt() and 0xFF) shl 8) or
    ((b[off + 2].toInt() and 0xFF) shl 16) or
    ((b[off + 3].toInt() and 0xFF) shl 24)

fun storeLe32Al2(b: ByteArray, off: Int, v: Int) {
  b[off] = (v and 0xFF).toByte()
  b[off + 1] = ((v ushr 8) and 0xFF).toByte()
  b[off + 2] = ((v ushr 16) and 0xFF).toByte()
  b[off + 3] = ((v ushr 24) and 0xFF).toByte()
}

fun chacha20BlockAl2(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
  val state = IntArray(16)
  state[0] = 0x61707865
  state[1] = 0x3320646e
  state[2] = 0x79622d32
  state[3] = 0x6b206574
  for (i in 0 until 8) state[4 + i] = loadLe32Al2(key, i * 4)
  state[12] = counter
  state[13] = loadLe32Al2(nonce, 0)
  state[14] = loadLe32Al2(nonce, 4)
  state[15] = loadLe32Al2(nonce, 8)
  val w = state.copyOf()
  fun qr(a: Int, b: Int, c: Int, d: Int) {
    w[a] += w[b]; w[d] = rotl32Al2(w[d] xor w[a], 16)
    w[c] += w[d]; w[b] = rotl32Al2(w[b] xor w[c], 12)
    w[a] += w[b]; w[d] = rotl32Al2(w[d] xor w[a], 8)
    w[c] += w[d]; w[b] = rotl32Al2(w[b] xor w[c], 7)
  }
  repeat(10) {
    qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
    qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
  }
  val out = ByteArray(64)
  for (i in 0 until 16) storeLe32Al2(out, i * 4, w[i] + state[i])
  return out
}

fun encryptAl2Lua(plain: ByteArray, relPath: String, isBytecode: Boolean): ByteArray {
  val seedA = intArrayOf(
    0x91, 0x3A, 0xF4, 0x18, 0x6C, 0xE2, 0x05, 0x7D,
    0xB8, 0x4E, 0x23, 0xA9, 0x56, 0xCF, 0x80, 0x14,
    0xD7, 0x61, 0x3B, 0xE8, 0x9A, 0x0C, 0x75, 0x42,
    0xF1, 0x2D, 0x86, 0xB3, 0x5F, 0x19, 0xC4, 0x6E
  )
  val seedB = intArrayOf(
    0xD3, 0x76, 0xC6, 0x5D, 0x3E, 0x91, 0x64, 0x12,
    0xFC, 0x2B, 0x48, 0xDE, 0x11, 0x8A, 0xF2, 0x77,
    0x88, 0x33, 0x5E, 0x9C, 0xD5, 0x4F, 0x19, 0x26,
    0xA7, 0x69, 0xD1, 0xE4, 0x30, 0x7C, 0x82, 0x0B
  )
  val key = ByteArray(32) { i -> (seedA[i] xor seedB[i]).toByte() }
  val nonceMd = MessageDigest.getInstance("SHA-256")
  nonceMd.update("AL2E-NONCE:".toByteArray(Charsets.UTF_8))
  nonceMd.update(relPath.toByteArray(Charsets.UTF_8))
  nonceMd.update(0)
  nonceMd.update(plain)
  val nonce = nonceMd.digest().copyOfRange(0, 12)
  val header = ByteArray(18)
  header[0] = 'A'.code.toByte(); header[1] = 'L'.code.toByte(); header[2] = '2'.code.toByte(); header[3] = 'E'.code.toByte()
  header[4] = 0x01
  header[5] = if (isBytecode) 0x01 else 0x00
  System.arraycopy(nonce, 0, header, 6, 12)
  val out = ByteArray(18 + plain.size + 8)
  System.arraycopy(header, 0, out, 0, 18)
  var offset = 0
  var counter = 1
  while (offset < plain.size) {
    val block = chacha20BlockAl2(key, counter++, nonce)
    val chunk = minOf(64, plain.size - offset)
    for (i in 0 until chunk) out[18 + offset + i] = (plain[offset + i].toInt() xor block[i].toInt()).toByte()
    offset += chunk
  }
  var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325u
  val prime = 0x100000001b3L
  for (b in header) { h = (h xor (b.toLong() and 0xFFL)) * prime }
  for (b in plain) { h = (h xor (b.toLong() and 0xFFL)) * prime }
  val block0 = chacha20BlockAl2(key, 0, nonce)
  for (i in 0 until 8) {
    out[18 + plain.size + i] = (((h ushr (i * 8)) and 0xFFL).toInt() xor block0[i].toInt()).toByte()
  }
  return out
}

fun findLuacBinary(explicit: String): File? {
  if (explicit.isNotEmpty()) {
    val f = File(explicit)
    if (f.isFile) return f
  }
  val isWin = System.getProperty("os.name").lowercase().contains("win")
  val names = if (isWin) listOf("luac54.exe", "luac.exe") else listOf("luac5.4", "luac54", "luac")
  val extraDirs = listOf(
    rootProject.file("tools"),
    rootProject.file("../autolua2-studio/resources/autolua2")
  )
  for (dir in extraDirs) {
    for (n in names) {
      val cand = File(dir, n)
      if (cand.isFile) return cand
    }
  }
  val pathEnv = System.getenv("PATH") ?: return null
  for (seg in pathEnv.split(File.pathSeparatorChar)) {
    if (seg.isBlank()) continue
    for (n in names) {
      val cand = File(seg, n)
      if (cand.isFile) return cand
    }
  }
  return null
}

val standaloneIconSpec = readStandaloneOpt("standaloneIcon", (standaloneAndroidMeta["icon"] as? String)?.trim() ?: "")
val standaloneSplashSpec = readStandaloneOpt("standaloneSplash", (standaloneAndroidMeta["splash"] as? String)?.trim() ?: "")
val standaloneFloatIconSpec = readStandaloneOpt("standaloneFloatIcon", (standaloneFloatMeta["icon"] as? String)?.trim() ?: "")
val hasCustomIcon = brandAssetExists(standaloneIconSpec)
val hasCustomSplash = brandAssetExists(standaloneSplashSpec)
val hasCustomFloatIcon = brandAssetExists(standaloneFloatIconSpec)

val floatDockSide = readStandaloneOpt(
  "standaloneFloatDockSide",
  (standaloneFloatMeta["dockSide"] as? String)?.trim()?.lowercase()?.takeIf { it == "left" || it == "right" } ?: "right"
)
val floatYRatio = (standaloneFloatMeta["yRatio"] as? Number)?.toFloat()?.coerceIn(0f, 1f) ?: 0.38f
val floatAutoHideMs = (standaloneFloatMeta["autoHideMs"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 3500L
val floatIdleAlpha = (standaloneFloatMeta["idleAlpha"] as? Number)?.toFloat()?.coerceIn(0.1f, 1f) ?: 0.48f
val floatHudEnabled = (standaloneFloatMeta["hudEnabled"] as? Boolean) ?: true
val floatVolumeKeyAction = (standaloneFloatMeta["volumeKeyAction"] as? String)?.trim()?.ifEmpty { "none" } ?: "none"

val standaloneAssetsRoot = layout.buildDirectory.dir("generated/standaloneAssets")
val standaloneProjectAssetDir = layout.buildDirectory.dir("generated/standaloneAssets/standalone_project")
val standaloneResRoot = layout.buildDirectory.dir("generated/standaloneRes")

val prepareStandaloneResources = tasks.register("prepareStandaloneResources") {
  group = "customTasks"
  description = "Stages custom launcher icon, splash, and float icon for standalone APK."
  outputs.dir(standaloneResRoot)
  inputs.property("standaloneIconSpec", standaloneIconSpec)
  inputs.property("standaloneSplashSpec", standaloneSplashSpec)
  inputs.property("standaloneFloatIconSpec", standaloneFloatIconSpec)
  inputs.property("standaloneProjectArg", standaloneProjectArg)

  doLast {
    val resDir = standaloneResRoot.get().asFile
    if (resDir.exists()) resDir.deleteRecursively()
    resDir.mkdirs()

    val kept = mutableListOf<String>()
    resolveBrandAssetBytes(standaloneIconSpec)?.let { (ext, bytes) ->
      val out = File(resDir, "mipmap-nodpi/ic_standalone_launcher.$ext")
      out.parentFile.mkdirs()
      out.writeBytes(bytes)
      kept.add("@mipmap/ic_standalone_launcher")
    }
    resolveBrandAssetBytes(standaloneSplashSpec)?.let { (ext, bytes) ->
      val out = File(resDir, "drawable-nodpi/bg_standalone_splash.$ext")
      out.parentFile.mkdirs()
      out.writeBytes(bytes)
      kept.add("@drawable/bg_standalone_splash")
    }
    resolveBrandAssetBytes(standaloneFloatIconSpec)?.let { (ext, bytes) ->
      val out = File(resDir, "drawable-nodpi/ic_standalone_float.$ext")
      out.parentFile.mkdirs()
      out.writeBytes(bytes)
      kept.add("@drawable/ic_standalone_float")
    }
    if (kept.isNotEmpty()) {
      val keepFile = File(resDir, "raw/standalone_keep.xml")
      keepFile.parentFile.mkdirs()
      keepFile.writeText(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
          "<resources xmlns:tools=\"http://schemas.android.com/tools\"\n" +
          "    tools:keep=\"${kept.joinToString(",")}\" />\n",
        Charsets.UTF_8
      )
    }
  }
}

val prepareStandaloneProject = tasks.register("prepareStandaloneProject") {
  group = "customTasks"
  description = "Bundles a single AutoLua2 project (directory or .zip) into standalone APK assets."
  outputs.dir(standaloneProjectAssetDir)
  inputs.property("standaloneProjectArg", standaloneProjectArg)
  inputs.property("standaloneProjectName", standaloneProjectName)
  inputs.property("standaloneProjectVersion", standaloneProjectVersion)
  inputs.property("standaloneMainEntry", standaloneMainEntry)
  inputs.property("standaloneInitEntry", standaloneInitEntry)
  inputs.property("standaloneBytecode", standaloneBytecode)
  inputs.property("standaloneEncrypt", standaloneEncrypt)
  if (standaloneSourceFile != null && standaloneSourceFile.exists()) {
    if (standaloneSourceFile.isDirectory) {
      inputs.dir(standaloneSourceFile)
    } else {
      inputs.file(standaloneSourceFile)
    }
  }

  doLast {
    val src = standaloneSourceFile
      ?: throw GradleException(
        "单项目独立打包缺少参数 -PstandaloneProject=<项目目录或zip路径>（也可在 app/standalone.properties 中配置）。\n" +
          "示例：.\\gradlew.bat :app:assembleStandaloneDebug -PstandaloneProject=\"C:\\path\\to\\my_project\"\n" +
          "如需打包 PC 联调接收器（Agent），请运行：.\\gradlew.bat :app:assembleAgentDebug"
      )
    if (!src.exists()) {
      throw GradleException("指定的独立打包项目不存在：${src.absolutePath}")
    }

    val outDir = standaloneProjectAssetDir.get().asFile
    if (outDir.exists()) {
      outDir.deleteRecursively()
    }
    outDir.mkdirs()

    if (src.isDirectory) {
      project.copy {
        from(src)
        into(outDir)
        exclude(
          ".git/**",
          ".git",
          ".github/**",
          ".vscode/**",
          ".autolua2/**",
          ".autoluaignore",
          ".luarc.json",
          ".DS_Store",
          "types/**",
          "node_modules/**",
          "build/**",
          "dist/**",
          "*.zip",
          "*.apk",
          "README.md"
        )
      }
    } else if (src.isFile && src.name.endsWith(".zip", ignoreCase = true)) {
      project.copy {
        from(zipTree(src))
        into(outDir)
        exclude(".DS_Store", "__MACOSX/**")
      }
    } else {
      throw GradleException("standaloneProject 必须是 AutoLua2 项目目录或 .zip 压缩包：${src.absolutePath}")
    }

    val requiredFiles = mutableListOf("package.json", standaloneMainEntry)
    val missing = requiredFiles.filter { !File(outDir, it).isFile }
    if (missing.isNotEmpty()) {
      throw GradleException(
        "独立打包项目结构不完整，缺少必需文件：${missing.joinToString(", ")}（来源：${src.absolutePath}）"
      )
    }

    // 可选对 Lua 5.4 引擎脚本 (src/**/*.lua) 执行 luac -s 去符号字节码编译与 AL2E 内存加密。
    // 注意：ui/**/*.lua 运行在 MLN Lite (LuaJ/Lua 5.1) 中，不参与 Lua 5.4 字节码/加密。
    val isReleaseRequested = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) } ||
      standaloneBytecodeArg.equals("true", ignoreCase = true) ||
      standaloneEncryptArg.equals("true", ignoreCase = true)
    if (isReleaseRequested && (standaloneBytecode || standaloneEncrypt)) {
      val luacBin = if (standaloneBytecode) findLuacBinary(standaloneLuacPath) else null
      if (standaloneBytecode && luacBin == null) {
        logger.warn("build.bytecode=true 但未找到 luac 5.4 可执行文件（可通过 -PluacPath 指定或放入 tools/），将跳过字节码编译。")
      }
      val luaSrcDir = File(outDir, "src")
      if (luaSrcDir.isDirectory) {
        var compiledCount = 0
        var encryptedCount = 0
        luaSrcDir.walkTopDown().filter { it.isFile && it.extension.equals("lua", ignoreCase = true) }.forEach { f ->
          val rel = f.relativeTo(outDir).invariantSeparatorsPath
          var bytes = f.readBytes()
          var isBc = false
          val alreadyEnc = bytes.size >= 5 && bytes[0] == 'A'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == '2'.code.toByte() && bytes[3] == 'E'.code.toByte() && bytes[4] == 0x01.toByte()
          if (!alreadyEnc && luacBin != null) {
            val tmpOut = File.createTempFile("al2_luac_", ".luac")
            try {
              val proc = ProcessBuilder(luacBin.absolutePath, "-s", "-o", tmpOut.absolutePath, f.absolutePath)
                .redirectErrorStream(true)
                .start()
              val outText = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
              val code = proc.waitFor()
              if (code != 0) {
                throw GradleException("luac -s 编译失败 ($rel): $outText")
              }
              bytes = tmpOut.readBytes()
              isBc = true
              compiledCount++
            } finally {
              tmpOut.delete()
            }
          }
          if (!alreadyEnc && standaloneEncrypt) {
            bytes = encryptAl2Lua(bytes, rel, isBc)
            encryptedCount++
          }
          f.writeBytes(bytes)
        }
        logger.lifecycle("Protected standalone Lua scripts: bytecode=$compiledCount, encrypted=$encryptedCount")
      }
    }

    // 生成文件清单与确定性内容哈希（不以 '.' 开头，避免被 aapt2 默认忽略）
    val relativeFiles = outDir.walkTopDown()
      .filter { it.isFile && it.name != "standalone_build_stamp.txt" && it.name != "standalone_manifest.txt" }
      .map { it.relativeTo(outDir).invariantSeparatorsPath }
      .sorted()
      .toList()
    File(outDir, "standalone_manifest.txt").writeText(relativeFiles.joinToString("\n"), Charsets.UTF_8)

    val md = MessageDigest.getInstance("SHA-256")
    md.update("$standaloneProjectName:$standaloneProjectVersion\n".toByteArray(Charsets.UTF_8))
    relativeFiles.forEach { rel ->
      val f = File(outDir, rel)
      md.update(rel.toByteArray(Charsets.UTF_8))
      md.update(0)
      md.update(f.readBytes())
      md.update(0)
    }
    val stamp = md.digest().joinToString("") { "%02x".format(it) }
    File(outDir, "standalone_build_stamp.txt").writeText(stamp, Charsets.UTF_8)
    logger.lifecycle("Prepared standalone project '$standaloneProjectName' v$standaloneProjectVersion from ${src.absolutePath} (${relativeFiles.size} files, stamp=${stamp.take(12)})")
  }
}

afterEvaluate {
  tasks.matching {
    it.name.startsWith("extractInclude") && it.name.endsWith("Proto")
  }.configureEach {
    dependsOn("installMLN")
  }
  tasks.matching {
    it.name.contains("Standalone") &&
      ((it.name.startsWith("preStandalone") && it.name.endsWith("Build")) ||
        it.name.contains("Lint") ||
        (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
        (it.name.startsWith("generate") && it.name.endsWith("Assets")))
  }.configureEach {
    dependsOn(prepareStandaloneProject)
  }
  tasks.matching {
    it.name.contains("Standalone") &&
      ((it.name.startsWith("preStandalone") && it.name.endsWith("Build")) ||
        it.name.contains("Lint") ||
        it.name.startsWith("extractDeepLinks") ||
        (it.name.startsWith("generate") && it.name.endsWith("Resources")) ||
        (it.name.startsWith("merge") && it.name.endsWith("Resources")) ||
        (it.name.startsWith("package") && it.name.endsWith("Resources")) ||
        (it.name.startsWith("parse") && it.name.endsWith("LocalResources")) ||
        (it.name.startsWith("map") && it.name.endsWith("SourceSetPaths")))
  }.configureEach {
    dependsOn(prepareStandaloneResources)
  }
}

android {
  namespace = "com.autolua.autolua2"
  compileSdk = 34
  ndkVersion = "25.2.9519653"

  packaging {
    resources {
      excludes += "META-INF/INDEX.LIST"
      excludes += "META-INF/io.netty.versions.properties"
      excludes += "META-INF/native-image/**"
    }
  }

  defaultConfig {
    applicationId = "com.autolua.autolua2"
    minSdk = 22
    targetSdk = 34
    versionCode = 2
    versionName = "0.3.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    manifestPlaceholders["appName"] = "AutoLua2 Agent"
    manifestPlaceholders["appIcon"] = "@mipmap/logo"
    buildConfigField("boolean", "ENABLE_OCR", "true")
  }

  val agentAbis = providers.gradleProperty("agentAbis").orNull
    ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

  flavorDimensions += "mode"
  productFlavors {
    create("agent") {
      dimension = "mode"
      isDefault = true
      applicationId = "com.autolua.autolua2"
      manifestPlaceholders["appName"] = "AutoLua2 Agent"
      manifestPlaceholders["appIcon"] = "@mipmap/logo"
      buildConfigField("boolean", "ENABLE_OCR", "true")
      if (agentAbis.isNotEmpty()) {
        ndk {
          abiFilters.clear()
          abiFilters.addAll(agentAbis)
        }
      }
    }
    create("standalone") {
      dimension = "mode"
      applicationId = standaloneAppId
      versionCode = standaloneVersionCode
      versionName = standaloneVersionName
      manifestPlaceholders["appName"] = standaloneAppName
      manifestPlaceholders["appIcon"] = if (hasCustomIcon) "@mipmap/ic_standalone_launcher" else "@mipmap/logo"
      manifestPlaceholders["standaloneProjectName"] = standaloneProjectName
      buildConfigField("String", "STANDALONE_PROJECT_NAME", "\"${escapeBuildConfigString(standaloneProjectName)}\"")
      buildConfigField("String", "STANDALONE_PROJECT_VERSION", "\"${escapeBuildConfigString(standaloneProjectVersion)}\"")
      buildConfigField("String", "STANDALONE_PROJECT_DESCRIPTION", "\"${escapeBuildConfigString(standaloneProjectDescription)}\"")
      buildConfigField("String", "STANDALONE_APP_NAME", "\"${escapeBuildConfigString(standaloneAppName)}\"")
      buildConfigField("String", "STANDALONE_INIT_ENTRY", "\"${escapeBuildConfigString(standaloneInitEntry)}\"")
      buildConfigField("String", "STANDALONE_MAIN_ENTRY", "\"${escapeBuildConfigString(standaloneMainEntry)}\"")
      buildConfigField("String", "STANDALONE_UI_ENTRY", "\"${escapeBuildConfigString(standaloneUiEntry)}\"")
      buildConfigField("String", "STANDALONE_PRELOAD_ENTRY", "\"${escapeBuildConfigString(standalonePreloadEntry)}\"")
      buildConfigField("String", "STANDALONE_LAUNCH_MODE", "\"${escapeBuildConfigString(standaloneLaunchMode)}\"")
      buildConfigField("String", "STANDALONE_PRESERVE_PATHS", "\"${escapeBuildConfigString(standalonePreservePaths.joinToString("\n"))}\"")
      buildConfigField("boolean", "ENABLE_OCR", standaloneIncludeOcr.toString())
      buildConfigField("boolean", "HAS_CUSTOM_SPLASH", hasCustomSplash.toString())
      buildConfigField("boolean", "HAS_CUSTOM_FLOAT_ICON", hasCustomFloatIcon.toString())
      buildConfigField("String", "FLOAT_DOCK_SIDE", "\"${escapeBuildConfigString(floatDockSide)}\"")
      buildConfigField("float", "FLOAT_Y_RATIO", "${floatYRatio}f")
      buildConfigField("long", "FLOAT_AUTO_HIDE_MS", "${floatAutoHideMs}L")
      buildConfigField("float", "FLOAT_IDLE_ALPHA", "${floatIdleAlpha}f")
      buildConfigField("boolean", "FLOAT_HUD_ENABLED", floatHudEnabled.toString())
      buildConfigField("String", "FLOAT_VOLUME_KEY_ACTION", "\"${escapeBuildConfigString(floatVolumeKeyAction)}\"")
      if (standaloneAbis.isNotEmpty()) {
        ndk {
          abiFilters.clear()
          abiFilters.addAll(standaloneAbis)
        }
      }
    }
  }

  sourceSets {
    named("agent") {
      java.srcDir("src/ocr/java")
      proto {
        srcDir("src/agent/proto")
      }
    }
    named("standalone") {
      assets.srcDir(standaloneAssetsRoot)
      res.srcDir(standaloneResRoot)
      java.srcDir(if (standaloneIncludeOcr) "src/ocr/java" else "src/noocr/java")
    }
  }

  val keystorePropsFile = rootProject.file("keystore.properties")
  val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
      keystorePropsFile.inputStream().bufferedReader(Charsets.UTF_8).use { load(it) }
    }
  }
  val releaseStorePath = providers.gradleProperty("signingStoreFile").orNull?.trim()
    ?.takeIf { it.isNotEmpty() } ?: keystoreProps.getProperty("storeFile")?.trim()
  val releaseStoreFile = releaseStorePath?.takeIf { it.isNotEmpty() }?.let { p ->
    val f = File(p)
    if (f.isAbsolute) f else rootProject.file(p)
  }

  signingConfigs {
    if (releaseStoreFile != null && releaseStoreFile.isFile) {
      create("release") {
        storeFile = releaseStoreFile
        storePassword = providers.gradleProperty("signingStorePassword").orNull
          ?: keystoreProps.getProperty("storePassword") ?: ""
        keyAlias = providers.gradleProperty("signingKeyAlias").orNull
          ?: keystoreProps.getProperty("keyAlias") ?: ""
        keyPassword = providers.gradleProperty("signingKeyPassword").orNull
          ?: keystoreProps.getProperty("keyPassword") ?: ""
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfigs.findByName("release")?.let { signingConfig = it }
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
  }
  kotlinOptions {
    jvmTarget = "1.8"
  }
  buildFeatures {
    viewBinding = true
    buildConfig = true
  }

  applicationVariants.all {
    val variant = this
    outputs.all {
      val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
      output.outputFileName = if (variant.flavorName == "standalone") {
        "${sanitizeFileName(standaloneProjectName)}_standalone_${variant.versionName}.apk"
      } else {
        "autolua2_agent_${variant.versionName}.apk"
      }
    }
  }
}

// 当未提供 standaloneProject 且未显式请求 standalone 任务时，保持 :app:assembleDebug 仅构建 Agent 联调版
val requestedTasks = gradle.startParameter.taskNames
val explicitlyRequestedStandalone = requestedTasks.any { it.contains("standalone", ignoreCase = true) }
if (standaloneProjectArg.isEmpty() && !explicitlyRequestedStandalone) {
  androidComponents {
    beforeVariants(selector().withFlavor("mode" to "standalone")) { variantBuilder ->
      variantBuilder.enable = false
    }
  }
}

protobuf {
  protobuf {
    protoc {
      artifact = if (osdetector.os == "osx") {
        "com.google.protobuf:protoc:3.25.3:osx-x86_64"
      } else {
        "com.google.protobuf:protoc:3.25.3"
      }
    }
  }
  generateProtoTasks {
    all().forEach { task ->
      task.builtins {
        create("java") {
          option("lite")
        }
      }
    }
  }
}

dependencies {
  implementation(project(":engine"))
  implementation(libs.androidx.activity)
  implementation(libs.androidx.lifecycle.livedata.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.ktx)
  implementation(libs.androidx.core)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.appcompat)
  implementation(libs.material)
  implementation(libs.androidx.constraintlayout)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.gson)

  implementation(fileTree("libs/${mlnVersion}").include("annotation.jar", "mlncore-release.aar", "mlnservice-release.aar"))
  kapt(fileTree("libs/${mlnVersion}").include("processor.jar"))
  kapt(libs.auto.common)
  kapt(libs.javapoet)
  constraints {
    add("kapt", "com.google.errorprone:error_prone_annotations:2.18.0") {
      because("auto-common 1.2 pulls 2.7.1 via guava 31.0.1-jre; align with locally cached 2.18.0")
    }
  }

  implementation(libs.glide.glide)
  annotationProcessor(libs.glide.compiler)
  api(libs.androidsvg)
  implementation(libs.kotlin.reflect)

  add("agentImplementation", libs.netty.all)
  add("agentImplementation", libs.protobuf.javalite)
  add("agentImplementation", fileTree("libs/${mlnVersion}").include("HotReload_Adapter-release.aar"))
  add("agentImplementation", "com.google.mlkit:text-recognition-chinese:16.0.0")

  if (standaloneIncludeOcr) {
    add("standaloneImplementation", "com.google.mlkit:text-recognition-chinese:16.0.0")
  }

  testImplementation(libs.junit)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.espresso.core)
}
