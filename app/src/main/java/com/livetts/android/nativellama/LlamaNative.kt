package com.livetts.android.nativellama

/**
 * Single entry point to the JNI bridge shipped as `libllama_jni.so`.
 *
 * Build artifact: `app/src/main/jniLibs/<abi>/libllama_jni.so` (see
 * `scripts/build-llama.ps1`). Supported ABIs: arm64-v8a, x86_64.
 *
 * JNI symbol contract (do not rename without updating native/llama_jni.cpp):
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeGetVersion
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeGetSystemInfo
 *
 * Scope note: this file only exposes build/version introspection. Model
 * loading and token streaming are owned by the LLM layer and must be added
 * here (new `external` methods plus matching C++ in native/llama_jni.cpp) so
 * that every layer keeps using one library and one class.
 */
object LlamaNative {

    private const val LIBRARY_NAME = "llama_jni"

    init {
        System.loadLibrary(LIBRARY_NAME)
    }

    /**
     * llama.cpp build version, e.g. `1.1.0-dev`.
     * Safe to call before any model is loaded.
     */
    fun version(): String = nativeGetVersion()

    /**
     * ggml backend inventory / CPU feature string. Initialises the llama
     * backend on first call. Never throws: failures are returned as text.
     */
    fun systemInfo(): String = nativeGetSystemInfo()

    private external fun nativeGetVersion(): String

    private external fun nativeGetSystemInfo(): String
}
