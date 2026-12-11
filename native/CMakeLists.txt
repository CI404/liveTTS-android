cmake_minimum_required(VERSION 3.22)

# ---------------------------------------------------------------------------
# libllama_jni.so
#
# llama.cpp + ggml are compiled as STATIC libraries against the llama.cpp
# source tree in the read-only HarmonyOS project (<assets-dir> is never written
# to), then linked into a single self-contained shared library so the APK only
# has to ship one .so per ABI.
#
# Built by scripts/build-llama.ps1, which supplies the NDK toolchain file,
# ANDROID_ABI, ANDROID_PLATFORM and ANDROID_STL=c++_static.
# ---------------------------------------------------------------------------

project(llama_jni C CXX)

set(LLAMA_CPP_SRC "<assets-dir>/tools/llama.cpp" CACHE PATH "llama.cpp source tree")

if (NOT EXISTS "${LLAMA_CPP_SRC}/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp source not found at LLAMA_CPP_SRC=${LLAMA_CPP_SRC}")
endif()

# Static libraries: everything ends up in libllama_jni.so.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "build llama.cpp and ggml as static libraries" FORCE)

# Only llama + ggml are required; drop every tool, example, test, server and
# the common/ helper library to keep the build small and fast.
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

# OpenMP is not usable from the NDK, and host CPU tuning must be disabled or
# the artifacts inherit the build machine's ISA (crashes on emulator / tablet).
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

add_subdirectory("${LLAMA_CPP_SRC}" "${CMAKE_BINARY_DIR}/llama.cpp")

add_library(llama_jni SHARED llama_jni.cpp)

target_include_directories(llama_jni PRIVATE "${LLAMA_CPP_SRC}/include")
# log (liblog) is required by __android_log_print: llama.cpp's own log lines
# have to reach logcat, otherwise a failed load in the field is invisible.
target_link_libraries(llama_jni PRIVATE llama log)
target_compile_features(llama_jni PRIVATE cxx_std_17)

set_target_properties(llama_jni PROPERTIES
    OUTPUT_NAME "llama_jni"
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/dist/${ANDROID_ABI}"
)
