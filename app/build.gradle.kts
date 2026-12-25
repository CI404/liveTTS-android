import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties
import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// External runtime assets are generated into build/, never committed.
val stagedAssetsDir = layout.buildDirectory.dir("stagedAssets")
val resolvedSourceRoot = providers.gradleProperty("livettsSourceRoot").orNull
    ?: System.getenv("LIVETTS_SRC") ?: ""
val externalAssetsEnabled = providers.gradleProperty("livettsExternalAssets").getOrElse("true").toBoolean()
val stageExternalAssets = tasks.register<Sync>("stageExternalAssets") {
    group = "livetts"
    val root = resolvedSourceRoot.takeIf { it.isNotBlank() }?.let(::File)
    fun source(relative: String): File? {
        val f = root?.let { File(it, relative) }
        if (f?.exists() != true) logger.lifecycle("livetts: missing $relative; affected feature will use text/empty-state fallback")
        return f?.takeIf { it.exists() }
    }
    source("entry/src/main/resources/rawfile/web")?.let {
        from(it) { include("index.html", "app.js", "style.css", "lib/**"); into("web") }
    }
    source("entry/src/main/resources/rawfile/g2p")?.let {
        from(it) { include("*.json", "licenses/**"); into("vits/g2p") }
    }
    for (name in listOf("hk416.text2dur.onnx", "hk416.mel2wav.onnx")) {
        source("vits/onnx/v2/$name")?.let { from(it) { into("vits/onnx") } }
    }
    val meta = listOf("_cards/hk416_src/vits/meta.json", "_cards/hk416/vits/meta.json")
        .mapNotNull { relative -> root?.let { File(it, relative) } }.firstOrNull { it.isFile }
        ?: file("src/main/host-config/meta.json")
    from(meta) { into("vits") }
    into(stagedAssetsDir)
}

android {
    namespace = "com.livetts.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.livetts.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "2.1.0"

        // arm64-v8a = real hardware, x86_64 = emulator (current gate).
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        compose = true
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

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Card voice (CardVoice.kt): MindSpore Lite 2.6.0 Android CPU runtime for the
    // `.ms` graphs shipped inside a character card. Local AAR, arm64-v8a + armeabi-v7a
    // native libraries only — there is no x86_64 build; on such devices the card voice
    // fails to load and ConversationController falls back to the built-in ONNX voice.
    // Source and SHA-256: docs/GPT_2026_12_26_INTEGRATION.md.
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
    tasks.matching { it.name.startsWith("lint") || it.name.contains("LintVital") }
        .configureEach { dependsOn("stageExternalAssets") }
}
