import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties
import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---------------------------------------------------------------------------
// ADR-004: large character assets are NOT copied into the repo.
// They are staged from the read-only HarmonyOS project into the APK at build
// time. Layout inside the APK (and therefore android_asset URLs) is:
//   assets/web/...            <- entry/src/main/resources/rawfile/web
//   assets/vits/onnx/...      <- E:/liveTTS/vits/onnx/v2 (two .onnx files only)
//   assets/vits/meta.json     <- entry/.../rawfile/models/hk416/meta.json
//   assets/vits/tts/*.json    <- entry/.../rawfile/models/hk416/tts (G2P dictionaries)
//
// NOTE the Live2D source is the *rawfile* copy, not E:/liveTTS/web.
// Both trees carry identical model_data.js / lib / live2d data, but only
// rawfile/web/app.js (26.5 KB) has the complete JS bridge
// (reloadModel / modelGen / setMouth / setMood / sayBi). E:/liveTTS/web/app.js
// is a stale 10.5 KB build whose bridge entry points silently do nothing.
// stageExternalAssets fails the build if the small file is picked up again.
//
// Canonical URL for the WebView: file:///android_asset/web/index.html
//
// GGUF models are deliberately NOT mounted here: they are 2.4 GB and are
// imported into filesDir at first run instead (see scripts/NOTES-A1.md).
//
// Flags:
//   -PlivettsSourceRoot=<path>       where the HarmonyOS project lives
//   -PlivettsExternalAssets=false    build a lean shell APK without the above
// ---------------------------------------------------------------------------
val stagedAssetsDir = layout.buildDirectory.dir("stagedAssets")

// AND-V3-006: 构建来源追溯。构建时真实读取当前仓库 HEAD，不硬编码、不伪造上一版本提交。
fun gitOutput(vararg args: String): String = try {
    val proc = ProcessBuilder("git", *args)
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val text = proc.inputStream.bufferedReader().use { it.readText() }.trim()
    if (proc.waitFor() == 0 && text.matches(Regex("[0-9a-f]{40}"))) text else "unavailable"
} catch (_: Exception) { "unavailable" }
fun String.buildConfigLiteral(): String =
    "\"" + replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""
val sourceCommit = gitOutput("rev-parse", "HEAD")
val sourceTreeHash = gitOutput("rev-parse", "HEAD^{tree}")
val buildTime = System.currentTimeMillis().toString()
val buildCommand = System.getenv("LIVETTS_BUILD_COMMAND")
    ?: ("gradlew " + gradle.startParameter.taskNames.joinToString(" "))

// Resolution order:
//   1. -PlivettsSourceRoot=...            (explicit)
//   2. LIVETTS_SRC environment variable   (CI / other machines)
//   3. E:/liveTTS if it exists            (this developer machine)
//   4. ""                                 (nothing -> shell APK, build still works)
// A fresh clone must never fail because the HarmonyOS project is absent.
val resolvedSourceRoot: String =
    providers.gradleProperty("livettsSourceRoot").orNull
        ?: System.getenv("LIVETTS_SRC")
        ?: "E:/liveTTS".takeIf { File(it).isDirectory }
        ?: ""

val webSrcDir: File? =
    resolvedSourceRoot.takeIf { it.isNotEmpty() }
        ?.let { File(it, "entry/src/main/resources/rawfile/web") }
val onnxSrcDir: File? =
    resolvedSourceRoot.takeIf { it.isNotEmpty() }
        ?.let { File(it, "vits/onnx/v2") }
// G2P dictionaries + card metadata. TtsEngine.create() needs all three, so the
// build stages them next to the ONNX files (APK paths are pinned by TtsConfig:
// vits/meta.json, vits/tts/accent_dict.json, vits/tts/kana_phoneme.json).
//
// Source chosen after checking every candidate on 2026-12-11:
//   - E:/liveTTS/entry/src/main/resources/rawfile/models/hk416/  <- USED
//     the very tree the HarmonyOS build consumes; sizes/SHA256 match the values
//     A2 recorded in docs/tts/kotlin/GRADLE_SNIPPET.md section 4.1:
//       meta.json            960 B  D187EA8E...A39AA
//       accent_dict.json  13,713 B  3901C195...C7D
//       kana_phoneme.json  9,371 B  BC536CF0...BC
//   - E:/liveTTS/vits/ holds only onnx/v2 + registry.json (no dictionaries)
//   - E:/liveTTS/_cards/hk416_full.lcard is a 118 MB ZIP container (PK header),
//     not a directory, so it cannot be used as a Gradle `from` source.
val cardModelsDir: File? =
    resolvedSourceRoot.takeIf { it.isNotEmpty() }
        ?.let { File(it, "entry/src/main/resources/rawfile/models/hk416") }
        ?.takeIf { it.isDirectory }

val hasWebAssets: Boolean = webSrcDir?.isDirectory == true
val hasOnnxAssets: Boolean = onnxSrcDir?.isDirectory == true
val hasCardAssets: Boolean = cardModelsDir?.isDirectory == true
// RC04 DS-11：中文 G2P 词典（与鸿蒙 `rawfile/g2p/zh_dict.json` 同一份文件）。
// 中文卡（如 furina_zh_v3）卡内不自带词典，统一从 APK assets `vits/tts/zh_dict.json` 读取；
// 快照模式（assets-link）里没有它，所以无论是否走快照都从鸿蒙 rawfile 复制进 stagedAssets。
val zhDictSrc: File? =
    resolvedSourceRoot.takeIf { it.isNotEmpty() }
        ?.let { File(it, "entry/src/main/resources/rawfile/g2p/zh_dict.json") }
        ?.takeIf { it.isFile }
val externalAssetsRequested: Boolean =
    providers.gradleProperty("livettsExternalAssets").getOrElse("true").toBoolean()
// Newer HarmonyOS trees no longer ship the legacy WebView and HK416 assets.
val snapshotDir = rootProject.file("assets-link")
val useSnapshot = !File(webSrcDir, "model_data.js").isFile || !hasCardAssets || !hasOnnxAssets
val externalAssetsEnabled = externalAssetsRequested && (!useSnapshot || snapshotDir.isDirectory)


if (externalAssetsRequested && !externalAssetsEnabled) {
    logger.lifecycle(
        "livetts: external character assets not found (no livettsSourceRoot / LIVETTS_SRC, " +
            "and E:/liveTTS is absent). Building a shell APK without assets/web or assets/vits. " +
            "Set -PlivettsSourceRoot=<path-to-liveTTS> to include them."
    )
}

val stageExternalAssets = tasks.register<Sync>("stageExternalAssets") {
    group = "livetts"
    description = "Stage web/ and ONNX TTS assets from the source project into build/stagedAssets."

    if (useSnapshot) {
        from(snapshotDir)
    } else if (hasWebAssets) {
        from(webSrcDir!!) { into("web") }
    }
    // TTS: A2 proved the two-stage v2 exports (text2dur -> mel2wav) are bit
    // identical to the three-stage hk416 exports, with fewer ops. Only those two
    // files ship; v2/ also holds *_io.npz / *.bin test vectors which must not
    // end up in the APK. Both ONNX files are fp32 (verified: zero float16
    // initializers), the fp16 switch in the MindSpore build was runtime only.
    if (!useSnapshot && hasOnnxAssets) {
        from(onnxSrcDir!!) {
            include("hk416.text2dur.onnx", "hk416.mel2wav.onnx")
            into("vits/onnx")
        }
    }
    // G2P data: small files, still taken from the source project so the repo
    // never carries a second copy. Without these TtsEngine.create() throws
    // TtsSetupException at runtime while the APK still builds fine.
    if (!useSnapshot && hasCardAssets) {
        from(File(cardModelsDir!!, "meta.json")) { into("vits") }
        from(File(cardModelsDir, "tts")) {
            include("accent_dict.json", "kana_phoneme.json")
            into("vits/tts")
        }
    }
    // 中文 G2P 词典：快照与直连两种模式都补进 `vits/tts/zh_dict.json`（G2P zh 路由从 assets 读取）。
    if (zhDictSrc != null) {
        from(zhDictSrc) { into("vits/tts") }
    }
    into(stagedAssetsDir)

    doLast {
        // Guard: a build that stages the ONNX models but not the G2P data
        // produces an APK that installs, starts, and then fails in
        // TtsEngine.create(). Fail the build instead of shipping that gap.
        if (hasOnnxAssets || useSnapshot) {
            val g2pAssets = listOf(
                "web/index.html", "web/model_data.js", "web/app.js",
                "vits/onnx/hk416.text2dur.onnx", "vits/onnx/hk416.mel2wav.onnx",
                "vits/meta.json",
                "vits/tts/accent_dict.json",
                "vits/tts/kana_phoneme.json",
            )
            for (relative in g2pAssets) {
                val file = stagedAssetsDir.get().file(relative).asFile
                if (!file.isFile) {
                    throw GradleException(
                        "staged assets are missing $relative (looked at ${file.absolutePath}). " +
                            "It is staged from " +
                            "entry/src/main/resources/rawfile/models/hk416 under livettsSourceRoot " +
                            "(currently '${cardModelsDir ?: "not found"}')."
                    )
                }
            }
            // RC04 DS-11：zh 词典也必须进 APK（缺失时中文卡无声）。源树不可用时只警告，
            // 保持「fresh clone 无鸿蒙源树也能出 shell APK」的既有约定。
            if (zhDictSrc != null) {
                val zhFile = stagedAssetsDir.get().file("vits/tts/zh_dict.json").asFile
                if (!zhFile.isFile) {
                    throw GradleException(
                        "staged assets are missing vits/tts/zh_dict.json (looked at ${zhFile.absolutePath}). " +
                            "It is staged from entry/src/main/resources/rawfile/g2p/zh_dict.json under " +
                            "livettsSourceRoot (currently '$resolvedSourceRoot')."
                    )
                }
            } else {
                logger.warn(
                    "livetts: zh_dict.json not staged (entry/src/main/resources/rawfile/g2p/zh_dict.json " +
                        "not found under livettsSourceRoot='$resolvedSourceRoot') -> zh cards keep the " +
                        "Japanese fallback voice and cannot speak Chinese"
                )
            }
            logger.lifecycle("staged TTS G2P assets: meta.json + accent_dict.json + kana_phoneme.json + zh_dict.json")
        }

        if (!hasWebAssets && !useSnapshot) {
            return@doLast
        }
        // Guard: the stale E:/liveTTS/web/app.js is a silent-failure trap.
        // Threshold note: the complete bridge is web/app.js at 26.5 KB
        // (611 lines, has reloadModel/modelGen/setMouth/setMood/sayBi); the
        // stale copy in E:/liveTTS/web is 10.5 KB (316 lines). 20 KB sits
        // between the two, with enough margin for future edits of either.
        val appJs = stagedAssetsDir.get().dir("web/app.js").asFile
        if (!appJs.isFile) {
            throw GradleException("staged assets are missing web/app.js (looked at ${appJs.absolutePath})")
        }
        if (appJs.length() < 20_000) {
            throw GradleException(
                "web/app.js is only ${appJs.length()} bytes; the complete JS bridge is about 26500 bytes " +
                    "while the stale copy is about 10750. Point livettsSourceRoot at " +
                    "entry/src/main/resources/rawfile/web, not at E:/liveTTS/web."
            )
        }
        logger.lifecycle("staged web/app.js = ${appJs.length()} bytes (expected ~26500)")
    }
}

android {
    namespace = "com.livetts.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.livetts.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 9
        versionName = "3.0.0"

        buildConfigField("String", "SOURCE_COMMIT", sourceCommit.buildConfigLiteral())
        buildConfigField("String", "SOURCE_TREE_HASH", sourceTreeHash.buildConfigLiteral())
        buildConfigField("String", "BUILD_COMMAND", buildCommand.buildConfigLiteral())
        buildConfigField("String", "BUILD_TIME", buildTime.buildConfigLiteral())

        // arm64-v8a = real hardware, x86_64 = emulator (current gate).
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // Keep .so files page-aligned inside the APK (API 23+ default).
            useLegacyPackaging = false
        }
    }


    // ---- 发布签名 ----
    // 关键信息不进仓库：优先读 local.properties（git-ignored），其次读环境变量。
    // 都没有时回退 debug 签名，保证「clone 下来就能构建 release」。
    signingConfigs {
        create("release") {
            val props = Properties()
            val lp = rootProject.file("local.properties")
            if (lp.exists()) lp.inputStream().use { props.load(it) }
            val ksPath = props.getProperty("release.keystore") ?: System.getenv("LIVETTS_KEYSTORE")
            if (!ksPath.isNullOrBlank()) {
                val f = rootProject.file(ksPath)
                if (f.exists()) {
                    storeFile = f
                    storePassword = props.getProperty("release.storePassword") ?: System.getenv("LIVETTS_STOREPASS")
                    keyAlias = props.getProperty("release.keyAlias") ?: "livetts"
                    keyPassword = props.getProperty("release.keyPassword")
                        ?: System.getenv("LIVETTS_KEYPASS")
                        ?: storePassword
                }
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (signingConfigs.getByName("release").storeFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    sourceSets.named("main") {
        if (externalAssetsEnabled) {
            assets.srcDir(stagedAssetsDir.get().asFile)
        }
    }
}

// Make the asset merge consume the staging output, which AGP cannot infer.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    if (externalAssetsEnabled) {
        dependsOn(stageExternalAssets)
    }
}

// 让 BuildConfig 生成任务感知 HEAD 变化，避免新提交后沿用旧 revision。
tasks.matching { it.name.startsWith("generate") && it.name.endsWith("BuildConfig") }.configureEach {
    inputs.property("sourceCommit", sourceCommit)
    inputs.property("sourceTreeHash", sourceTreeHash)
    inputs.property("buildTime", buildTime)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(files("libs/mindspore-lite-2.6.0.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // TTS: ONNX Runtime for the two-stage VITS pipeline (text2dur -> mel2wav).
    // Full (not mobile) Android AAR: the graphs need Trilu / LayerNormalization /
    // Softplus / Erf / GreaterOrEqual, which the discontinued mobile package lacks.
    // Same version as the PC probe that produced the bit-exact reference values.
    // The AAR also merges INTERNET / ACCESS_NETWORK_STATE permissions and a
    // telemetry ContentProvider into the manifest; AndroidManifest.xml removes
    // both, see docs/tts/kotlin/GRADLE_SNIPPET.md section 3.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    // A6 (Miuix UI): BOM moved 2024.12.01 -> 2026.03.00 on purpose.
    // Miuix 0.8.8 is built against Compose Multiplatform 1.10.3, whose Android
    // variants are facades over androidx.compose 1.10.5. BOM 2026.03.00 is the
    // BOM that resolves ui/foundation/runtime to exactly 1.10.5, keeping the
    // whole Compose stack aligned while Miuix is on the classpath.
    val composeBom = platform("androidx.compose:compose-bom:2026.03.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // Miuix (MIUI/HyperOS 风格组件库, Apache-2.0)。只引核心模块：
    // preference / icons-symbol / squircle / blur 当前两个页面用不到，不加。
    // 版本锁死 0.8.8 —— 它是唯一发布到 Maven Central 的聚合包，且与上面的 BOM
    // 全栈对齐（CMP 1.10.3 -> androidx 1.10.5）。Miuix 自述 experimental，禁止用 + 号版本。
    implementation("top.yukonga.miuix.kmp:miuix:0.8.8")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // A11 (人格层): the persona package is pure Kotlin on purpose (no android.* imports),
    // so it is covered by plain JVM unit tests under app/src/test. This is the only
    // dependency A11 adds and it never reaches the APK (testImplementation).
    testImplementation("junit:junit:4.13.2")
    // org.json 在 unit test 里只有桩实现（Method not mocked）→ 测试用真实实现
    testImplementation("org.json:json:20240303")
}

// release 构建的 lint 任务需要先完成资产同步，否则 Gradle 报隐式依赖错误。
if (externalAssetsEnabled) {
    tasks.matching { it.name.contains("lint", ignoreCase = true) }
        .configureEach { dependsOn("stageExternalAssets") }
}

// RC03：时区矩阵注入。Windows 上 TZ 环境变量对 JVM 无效（TimeZone.getDefault 仍取系统时区），
// 所以由 `-PlivettsTestTz=<ZoneId>` 显式把 user.timezone 注入**测试工作 JVM**，并在
// livetts.expectedTz 里留下期望值供 Rc03RuntimeTzTest 断言"测试确实跑在该时区"。
// 不传该参数时保持 JVM 默认时区，不影响普通构建。
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val testTz = providers.gradleProperty("livettsTestTz").orNull?.trim().orEmpty()
    if (testTz.isNotEmpty()) {
        systemProperty("user.timezone", testTz)
        systemProperty("livetts.expectedTz", testTz)
    }
}
