import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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

// Resolution order:
//   1. -PlivettsSourceRoot=...            (explicit)
//   2. LIVETTS_SRC environment variable   (CI / other machines)
//   3. E:/liveTTS if it exists            (this developer machine)
//   4. ""                                 (nothing -> shell APK, build still works)
// A fresh clone must never fail because the HarmonyOS project is absent.
val resolvedSourceRoot: String =
    providers.gradleProperty("livettsSourceRoot").orNull
        ?: System.getenv("LIVETTS_SRC")
        ?: "E:/liveTTS".takeIf { java.io.File(it).isDirectory }
        ?: ""

val webSrcDir: java.io.File? =
    resolvedSourceRoot.takeIf { it.isNotEmpty() }
        ?.let { java.io.File(it, "entry/src/main/resources/rawfile/web") }
val onnxSrcDir: java.io.File? =
    resolvedSourceRoot.takeIf { it.isNotEmpty() }
        ?.let { java.io.File(it, "vits/onnx/v2") }

val hasWebAssets: Boolean = webSrcDir?.isDirectory == true
val hasOnnxAssets: Boolean = onnxSrcDir?.isDirectory == true
val externalAssetsRequested: Boolean =
    providers.gradleProperty("livettsExternalAssets").getOrElse("true").toBoolean()
val externalAssetsEnabled: Boolean = externalAssetsRequested && (hasWebAssets || hasOnnxAssets)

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

    if (hasWebAssets) {
        from(webSrcDir) { into("web") }
    }
    // TTS: A2 proved the two-stage v2 exports (text2dur -> mel2wav) are bit
    // identical to the three-stage hk416 exports, with fewer ops. Only those two
    // files ship; v2/ also holds *_io.npz / *.bin test vectors which must not
    // end up in the APK. Both ONNX files are fp32 (verified: zero float16
    // initializers), the fp16 switch in the MindSpore build was runtime only.
    if (hasOnnxAssets) {
        from(onnxSrcDir) {
            include("hk416.text2dur.onnx", "hk416.mel2wav.onnx")
            into("vits/onnx")
        }
    }
    into(stagedAssetsDir)

    doLast {
        if (!hasWebAssets) {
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
        versionCode = 1
        versionName = "0.1.0"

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

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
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
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
