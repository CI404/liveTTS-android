package com.livetts.android.nativellama

/**
 * Single entry point to the JNI bridge shipped as `libllama_jni.so`.
 *
 * Build artifact: `app/src/main/jniLibs/<abi>/libllama_jni.so` (see
 * `scripts/build-llama.ps1`; the script copies the stripped .so into
 * jniLibs itself, so there is no manual sync step). Supported ABIs:
 * arm64-v8a, x86_64.
 *
 * JNI symbol contract (do not rename without updating native/llama_jni.cpp):
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeGetVersion
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeGetSystemInfo
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeInit
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeFree
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeGenerate
 *   Java_com_livetts_android_nativellama_LlamaNative_nativePartial
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeStats
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeStop
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeRssMb
 *   Java_com_livetts_android_nativellama_LlamaNative_nativeModelInfo
 *
 * Threading contract:
 *  - [initModel] and [generate] block for seconds and must run on a worker
 *    thread. Nothing here hops to the main thread on its own.
 *  - While [generate] runs, another thread may call [partial], [stats],
 *    [rssMb] and [stop] at any time; the native side guards them with a mutex
 *    (stop is a plain atomic flag).
 *  - Native never calls back into the JVM. Streaming is Kotlin-side polling of
 *    [partial]; see the header comment in native/llama_jni.cpp for why.
 */
object LlamaNative {

    private const val LIBRARY_NAME = "llama_jni"

    /**
     * Inherited context parameters (docs/assets/PARAMS_INHERIT.md §2 and §5).
     * Changing these requires changing the native defaults in the same commit;
     * the decode loop bound uses the same n_ctx value, so they cannot drift.
     */
    const val DEFAULT_N_CTX = 2048
    const val DEFAULT_N_THREADS = 4
    const val MAX_TOKENS = 30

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

    /**
     * Load a GGUF model and build the context.
     *
     * Blocking (a 1.2 GB file on the emulator takes seconds to tens of
     * seconds). Returns `null` on success, or a human readable error that
     * already contains the tail of the llama.cpp log.
     */
    fun initModel(
        modelPath: String,
        nCtx: Int = DEFAULT_N_CTX,
        nThreads: Int = DEFAULT_N_THREADS,
    ): String? {
        val err = nativeInit(modelPath, nCtx, nThreads)
        return err.ifEmpty { null }
    }

    /**
     * Free the context and the model. Safe to call when nothing is loaded.
     * Must not be called while [generate] is running.
     */
    fun free() {
        nativeFree()
    }

    /**
     * Run one ChatML turn and return when decoding has finished.
     *
     * The prompt is assembled natively, byte for byte:
     * `<|im_start|>system\n{system}<|im_end|>\n`
     * `<|im_start|>user\n{user}<|im_end|>\n`
     * `<|im_start|>assistant\n`
     *
     * The first block (the system turn) is the same on every call, so the
     * native side prefills it once and keeps it as a context state block
     * (`llama_state_seq_get_data`/`set_data`); later turns restore it and only
     * prefill the user part. The block is rebuilt when `system` changes; see
     * [stats] for the per-turn path, and the header of native/llama_jni.cpp for
     * why a whole state block instead of trimming the KV cache.
     *
     * The block also covers the constant `<|im_start|>user\n` header, so the
     * per-turn prefill never pays for it (the prompt bytes are identical: only
     * the split point moves). `"<modelPath>.think.txt"` selects the assistant
     * prefix variant (`full` = `<think>\n\n</think>\n\n`, the default and the
     * only one that keeps the small models out of thinking mode; `bare` =
     * `<think></think>`; `none` = nothing) - an A/B switch, not a tuning knob.
     *
     * The block is also persisted as `"<modelPath>.warm.bin"` (header with a
     * fingerprint + token ids + state bytes, checksummed). A cold start that
     * finds a matching file skips the system-turn prefill entirely: on the 2B
     * that is ~1.0 s instead of ~12 s, and on the 4B ~1.7 s instead of ~34 s.
     * The fingerprint covers model size+mtime, n_ctx, KV type, llama.cpp
     * version, the system prompt bytes and the split point, so a different
     * model / persona / context parameters silently rebuild the block instead
     * of restoring something wrong. Stale caches for deleted models are removed
     * at init; a truncated or bit-flipped file is detected (size + checksum)
     * and rebuilt without a word to the user.
     *
     * Blocking. Returns `null` on success, or an error string. While it runs,
     * poll [partial] from another thread for the incremental text.
     */
    fun generate(
        system: String,
        user: String,
        maxTokens: Int = MAX_TOKENS,
    ): String? {
        val err = nativeGenerate(system, user, maxTokens)
        return err.ifEmpty { null }
    }

    /** Incremental text plus the "still generating" flag. */
    class Partial(val done: Boolean, val text: String)

    /**
     * "1|text" while decoding, "0|text" when finished — the 0=done encoding is
     * inherited from the HarmonyOS bridge on purpose (downstream code relies on
     * it), so it is decoded here and never leaked to callers.
     */
    fun partial(): Partial {
        val raw = nativePartial()
        val bar = raw.indexOf('|')
        if (bar < 0) {
            return Partial(true, raw)
        }
        return Partial(raw[0] == '0', raw.substring(bar + 1))
    }

    /**
     * Last run's statistics, e.g.
     * `prefill=1234ms decode=145ms/token first=1400ms n=28 prompt=93 reuse=71 total=5300ms rss=1780MB early=0 warm=snapshot`
     *
     * `warm=` is the prefill path the turn actually took (A9):
     *  - `build`    the invariant ChatML system turn was prefilled and captured
     *               as a context state block on this turn (first turn for the
     *               current system prompt; it costs one full prefill plus the
     *               state copy and nothing after that);
     *  - `snapshot` the block was restored and verified, only the new user tokens
     *               were prefilled — this is the fast path, `reuse=` says how
     *               many prompt tokens came from the block;
     *  - `fallback` the block was unusable or the restore verification failed,
     *               so the turn fell back to a full prefill (slow but correct);
     *  - `off`      disabled by `<modelPath>.warm.txt` containing `off`.
     *
     * The switch is a file on purpose: on-device A/B needs no rebuild, only
     * `adb shell "echo off > .../models/<model>.warm.txt"` and an app restart.
     * The same file containing `verify` additionally re-serialises the restored
     * sequence and byte-compares it with the block after every restore (one
     * extra block copy, diagnostic only, logcat says `warm: verify ... equal=1`).
     * The block lives in native memory next to the context and is dropped on
     * every [initModel] / [free] (model, n_ctx or system prompt change).
     */
    fun stats(): String = nativeStats()

    /** Ask the running [generate] to stop after the current token. Idempotent. */
    fun stop() {
        nativeStop()
    }

    /** `/proc/self/status` VmRSS in MB, or -1 if the file is unreadable. */
    fun rssMb(): Int = nativeRssMb()

    /** "desc | params=..B | file=..MB | kv=.. | repack=.. | threads=.." */
    fun modelInfo(): String = nativeModelInfo()

    private external fun nativeGetVersion(): String

    private external fun nativeGetSystemInfo(): String

    private external fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): String

    private external fun nativeFree()

    private external fun nativeGenerate(system: String, user: String, maxTokens: Int): String

    private external fun nativePartial(): String

    private external fun nativeStats(): String

    private external fun nativeStop()

    private external fun nativeRssMb(): Int

    private external fun nativeModelInfo(): String
}
