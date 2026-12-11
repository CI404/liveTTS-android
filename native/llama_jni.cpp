// JNI surface of libllama_jni.so.
//
// P1 scope: only build / backend introspection, so that the shell APK can prove
// the NDK toolchain, the llama.cpp static link and the Java/Kotlin bridge all
// work. Model loading, prompt eval and token streaming belong to the LLM layer;
// when they are added, keep them in this file and in LlamaNative.kt so that the
// app keeps exactly one native library and one accessor class.

#include <jni.h>

#include <mutex>
#include <string>

#include "llama.h"

namespace {

std::once_flag g_backend_once;

void ensure_backend() {
    std::call_once(g_backend_once, []() { llama_backend_init(); });
}

jstring to_jstring(JNIEnv * env, const std::string & text) {
    return env->NewStringUTF(text.c_str());
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeGetVersion(JNIEnv * env, jobject /* thiz */) {
    const char * version = llama_version();
    return to_jstring(env, version != nullptr ? std::string(version) : std::string("unknown"));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeGetSystemInfo(JNIEnv * env, jobject /* thiz */) {
    std::string info;
    try {
        ensure_backend();
        const char * raw = llama_print_system_info();
        info = raw != nullptr ? std::string(raw) : std::string("unavailable");
    } catch (...) {
        info = "unavailable (exception while probing backends)";
    }
    return to_jstring(env, info);
}
