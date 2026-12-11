// JNI surface of libllama_jni.so.
//
// One library, one accessor class (LlamaNative.kt). Everything the LLM layer
// needs lives here: model load, ChatML prompt assembly, streaming decode,
// per-run statistics and an RSS probe.
//
// ---------------------------------------------------------------------------
// Streaming design: Kotlin polls, native never calls back into the JVM.
//
//   nativeGenerate(...) is a *blocking* call that runs the whole decode loop.
//   The Kotlin side runs it on a worker thread; a second thread polls
//   nativePartial() and repaints. This is the same shape as the HarmonyOS
//   build (napi_init.cpp used getPartial() polling) and it is deliberately
//   the simplest reliable option:
//
//     * no JNI callback machinery: no AttachCurrentThread on a native worker,
//       no global JNIEnv, no risk of calling into a recycled Activity,
//     * no cross-thread exception handling (a Java exception thrown inside a
//       native-called callback would be pending on the still-attached thread),
//     * the only shared state is a std::string under a mutex, so a poll that
//       lands between tokens can never corrupt the context,
//     * stop/cancel is a flag, not a lock: nativeStop() only flips an atomic.
//
//   Polling costs are negligible at 25/60 ms because each poll copies at most
//   a few hundred bytes of UTF-8.
//
// ---------------------------------------------------------------------------
// Inherited parameters (docs/assets/PARAMS_INHERIT.md), do not "tune" these:
//   n_ctx=2048, n_batch=128, n_ubatch=256, n_outputs_max=1, n_threads=4,
//   flash_attn=ENABLED, KV=Q8_0 with a 3-level fallback (Q8_0 -> F16 -> plain),
//   use_extra_bufts = (model < 1.7 GB), overridable by "<model>.repack.txt",
//   sampler = penalties(last_n=96, repeat=1.3) -> top_k 40 -> top_p 0.9 ->
//   temp 0.75 -> dist, sampler reset on every run, MAX_TOKENS=30.
//
// Warm KV snapshot (A9): the invariant ChatML system turn is prefilled once and
// kept as a per-sequence context state block, overridable by "<model>.warm.txt".
// See the long comment above EnsureWarmSnapshotLocked() for why it is a whole
// state block instead of KV trimming, and why it is built lazily.

#include <jni.h>

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <dirent.h>
#include <sys/stat.h>
#include <unistd.h>

#include "llama.h"

namespace {

constexpr const char * kTag = "LlamaJni";

constexpr int kDefaultCtx      = 2048;
constexpr int kDefaultThreads  = 4;
constexpr int kDefaultMaxTokens = 128;

// Qwen3.5's own chat_template (enable_thinking=false branch) emits exactly
// this after "<|im_start|>assistant\n". Without it the 2B model spends its
// whole 30-token budget inside <think> and never reaches the "|||" separator.
// Keep it a separate constant so the A/B is a one-line change, and so the
// ChatML bytes above stay byte-identical to the spec in
// docs/assets/PERSONA_PORT.md section 2.4.
constexpr const char * kAssistantPrefix = "<think>\n\n</think>\n\n";

// Assistant-prefix variants, selectable at runtime through "<model>.think.txt"
// (A9 A/B switch; see docs/perf and the delivery notes in the commit):
//   0 "full" (default) : "<think>\n\n</think>\n\n"   - PERSONA_PORT.md §2.4 point 3
//   1 "none"           : ""                         - costs 0 tokens
//   2 "bare"           : "<think></think>"          - cheapest tagged form; the
//                        spec says the newline form above is closer to the
//                        model's training distribution
// This is the single knob for "how many of the fixed per-turn tokens does the
// assistant prefix cost"; the ChatML scaffolding around it is not negotiable.
const char * AssistantPrefixFor(int mode) {
    switch (mode) {
        case 1:  return "";
        case 2:  return "<think></think>";
        default: return kAssistantPrefix;
    }
}

const char * AssistantPrefixName(int mode) {
    switch (mode) {
        case 1:  return "none";
        case 2:  return "bare";
        default: return "full";
    }
}

std::once_flag g_backend_once;
std::mutex     g_log_mtx;
std::string    g_last_log;

void LogI(const char * fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    __android_log_vprint(ANDROID_LOG_INFO, kTag, fmt, ap);
    va_end(ap);
}

// llama.cpp writes its own progress/errors to the log callback. Forward them
// to logcat (stderr of a native library does NOT reach logcat on Android) and
// keep the tail so a failed load can report the real reason to Kotlin.
void CaptureLog(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr) {
        return;
    }
    std::string line(text);
    while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) {
        line.pop_back();
    }
    if (line.empty()) {
        return;
    }
    const int prio = (level == GGML_LOG_LEVEL_ERROR) ? ANDROID_LOG_ERROR
                   : (level == GGML_LOG_LEVEL_WARN)  ? ANDROID_LOG_WARN
                                                     : ANDROID_LOG_INFO;
    __android_log_write(prio, kTag, line.c_str());
    std::lock_guard<std::mutex> lk(g_log_mtx);
    if (g_last_log.size() < 8192) {
        g_last_log += line;
        g_last_log += '\n';
    }
}

std::string TakeLastLog() {
    std::lock_guard<std::mutex> lk(g_log_mtx);
    std::string out = g_last_log;
    g_last_log.clear();
    return out;
}

void ClearLastLog() {
    std::lock_guard<std::mutex> lk(g_log_mtx);
    g_last_log.clear();
}

void EnsureBackend() {
    std::call_once(g_backend_once, []() {
        llama_backend_init();
        llama_log_set(CaptureLog, nullptr);
    });
}

// ---------------------------------------------------------------------------
// String marshalling.
//
// NewStringUTF interprets its input as *modified* UTF-8: a 4-byte sequence is
// not valid input there. Japanese/Chinese are 3-byte and would survive, but
// model output can contain emoji, so decode to UTF-16 and call NewString.
// ---------------------------------------------------------------------------
jstring ToJString(JNIEnv * env, const std::string & s) {
    std::vector<jchar> u16;
    u16.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0xFFFD;
        size_t len = 1;
        if (c < 0x80) {
            cp = c;
        } else if ((c & 0xE0) == 0xC0) {
            cp = c & 0x1F;
            len = 2;
        } else if ((c & 0xF0) == 0xE0) {
            cp = c & 0x0F;
            len = 3;
        } else if ((c & 0xF8) == 0xF0) {
            cp = c & 0x07;
            len = 4;
        } else {
            cp = 0xFFFD;
        }
        if (len > 1) {
            if (i + len > s.size()) {
                cp = 0xFFFD;
                len = 1;
            } else {
                for (size_t k = 1; k < len; ++k) {
                    const unsigned char cc = static_cast<unsigned char>(s[i + k]);
                    if ((cc & 0xC0) != 0x80) {
                        cp = 0xFFFD;
                        len = 1;
                        break;
                    }
                    cp = (cp << 6) | (cc & 0x3F);
                }
            }
        }
        i += len;
        if (cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            cp = 0xFFFD;
        }
        if (cp >= 0x10000) {
            cp -= 0x10000;
            u16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            u16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        } else {
            u16.push_back(static_cast<jchar>(cp));
        }
    }
    return env->NewString(u16.data(), static_cast<jsize>(u16.size()));
}

std::string FromJString(JNIEnv * env, jstring js) {
    if (js == nullptr) {
        return {};
    }
    const char * raw = env->GetStringUTFChars(js, nullptr);
    if (raw == nullptr) {
        return {};
    }
    std::string out(raw);
    env->ReleaseStringUTFChars(js, raw);
    return out;
}

// /proc/self/status VmRSS in MB. Same probe as the HarmonyOS build so the
// numbers are comparable; Debug.MemoryInfo uses a different accounting.
long RssMb() {
    FILE * f = fopen("/proc/self/status", "r");
    if (f == nullptr) {
        return -1;
    }
    char line[256];
    long kb = -1;
    while (fgets(line, sizeof(line), f) != nullptr) {
        if (std::strncmp(line, "VmRSS:", 6) == 0) {
            long v = 0;
            if (sscanf(line + 6, "%ld", &v) == 1) {
                kb = v;
            }
            break;
        }
    }
    fclose(f);
    return kb < 0 ? -1 : (kb / 1024);
}

// ---------------------------------------------------------------------------
// One session per process, matching "one library, one class".
//   run_mtx   : serialises init / free / generate (generate is blocking and
//               must never overlap another generate or a free).
//   pub_mtx   : guards the streaming buffer + stats, held only for a memcpy.
// ---------------------------------------------------------------------------
struct Session {
    llama_model *       model = nullptr;
    llama_context *     ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_sampler *     smpl  = nullptr;
    llama_batch_ext *   batch = nullptr;

    std::mutex run_mtx;
    std::mutex pub_mtx;

    std::string partial;        // text generated so far
    bool        partialDone = true;
    bool        busy        = false;
    std::string stats;          // last run, human readable

    std::atomic<bool> stop { false };

    int  nCtx     = kDefaultCtx;
    int  nThreads = kDefaultThreads;
    bool repack   = false;
    long modelBytes = 0;
    std::string modelPath;
    std::string modelInfo;

    // ---- warm KV snapshot (A9) -------------------------------------------
    // warmState  : llama_state_seq_get_data bytes for sequence 0, captured the
    //              moment the ChatML system turn had been prefilled.
    // warmTokens : the exact token sequence that state belongs to. A block is
    //              only reusable for a prompt whose leading tokens match it 1:1.
    // warmSystem : the system prompt string it was built from, so a persona
    //              change rebuilds once instead of failing every turn.
    // warmOn     : "<model>.warm.txt" == "off" disables the fast path.
    // warmVerify : the same file contains "verify" -> re-serialise the restored
    //              sequence and memcmp it with the block (diagnostic, costs one
    //              extra block copy per turn; off by default).
    bool                     warmOn = true;
    bool                     warmVerify = false;
    std::vector<uint8_t>     warmState;
    std::vector<llama_token> warmTokens;
    std::string              warmSystem;
    // Which boundary the block covers: true = "...<|im_end|>\n<|im_start|>user\n"
    // (saves the user header on every turn), false = system turn only.
    bool                     warmUserHeader = true;
    // Set when a block built with the user header did not match the actual
    // prompt: the header can merge with the first user token, so stay on the
    // system-only boundary for the rest of this context instead of thrashing.
    bool                     warmExtBroken = false;
    // Assistant prefix variant (AssistantPrefixFor): 0 full, 1 none, 2 bare.
    int                      thinkMode = 0;
    bool                     breakdownLogged = false;

    // ---- disk persistence of the block -----------------------------------
    // The block is written next to the model as "<model>.warm.bin" so a cold
    // start can skip the system-turn prefill entirely (that is 34 s on the 4B
    // with the current 283-token system prompt). Everything that can change the
    // block's meaning is part of the file's fingerprint; see WarmFileHeader.
    int                      kvLevel = 0;          // 0 Q8_0, 1 F16, 2 default
    uint64_t                 modelMtime = 0;
    uint64_t                 libVersionHash = 0;
    // A block that came from disk must prove itself once (byte compare) before
    // it is trusted for the rest of the process.
    bool                     warmVerifyPending = false;
};

Session g_session;

void FreeLocked() {
    if (g_session.batch != nullptr) {
        llama_batch_ext_free(g_session.batch);
        g_session.batch = nullptr;
    }
    if (g_session.smpl != nullptr) {
        llama_sampler_free(g_session.smpl);
        g_session.smpl = nullptr;
    }
    if (g_session.ctx != nullptr) {
        llama_free(g_session.ctx);
        g_session.ctx = nullptr;
    }
    if (g_session.model != nullptr) {
        llama_model_free(g_session.model);
        g_session.model = nullptr;
    }
    g_session.vocab = nullptr;
    g_session.modelInfo.clear();
    g_session.modelPath.clear();
    g_session.modelBytes = 0;
    // The snapshot belongs to the context that produced it: a model reload, a
    // new context or a different n_ctx invalidates it unconditionally (and
    // returning the memory matters on a phone).
    std::vector<uint8_t>().swap(g_session.warmState);
    g_session.warmTokens.clear();
    g_session.warmSystem.clear();
    std::lock_guard<std::mutex> lk(g_session.pub_mtx);
    g_session.partial.clear();
    g_session.partialDone = true;
    g_session.busy = false;
}

// Fill a batch with `n` tokens starting at position `pos0`, asking for logits
// on the last one only (n_outputs_max = 1).
void SetBatchTokens(llama_batch_ext * batch, const llama_token * tokens, int32_t n, llama_pos pos0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        const llama_pos pos = pos0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    llama_batch_ext_set_output_logits(batch, n - 1, true);
}

// ---- early stop: the bilingual answer is complete (see napi_init.cpp) ----
// Only UTF-8 bytes are scanned; the full-width punctuation byte patterns are
// fixed: U+3002 = E3 80 82, U+FF01 = EF BC 81, U+FF1F = EF BC 9F.
bool HasSentenceEnd(const std::string & s, size_t from) {
    for (size_t i = from; i < s.size(); ++i) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        if (c == '!' || c == '?') {
            return true;
        }
        if (c == 0xE3 && i + 2 < s.size() &&
            static_cast<unsigned char>(s[i + 1]) == 0x80 &&
            static_cast<unsigned char>(s[i + 2]) == 0x82) {
            return true;
        }
        if (c == 0xEF && i + 2 < s.size() &&
            static_cast<unsigned char>(s[i + 1]) == 0xBC &&
            (static_cast<unsigned char>(s[i + 2]) == 0x81 ||
             static_cast<unsigned char>(s[i + 2]) == 0x9F)) {
            return true;
        }
    }
    return false;
}

bool ShouldStopBilingual(const std::string & out) {
    const size_t sep = out.find("|||");
    if (sep == std::string::npos || sep == 0) {
        return false;
    }
    return HasSentenceEnd(out, sep + 3);
}

// ChatML, byte for byte, split at the boundary the warm snapshot reuses
// (docs/assets/PERSONA_PORT.md section 2.4):
//   prefix (snapshot): <|im_start|>system\n{sys}<|im_end|>\n [+ <|im_start|>user\n]
//   user   part:       {user}<|im_end|>\n<|im_start|>assistant\n<assistant prefix>
// Concatenated, the two halves are the old single-string prompt byte for byte.
constexpr const char * kUserHeader = "<|im_start|>user\n";

std::string BuildSystemPart(const std::string & system) {
    std::string p;
    p.reserve(system.size() + 32);
    p += "<|im_start|>system\n";
    p += system;
    p += "<|im_end|>\n";
    return p;
}

// What the snapshot covers. The user header is a constant, so it can be
// prefilled once; see EnsureWarmSnapshotLocked() for why that is optional.
std::string BuildWarmPrefix(const std::string & system, bool withUserHeader) {
    std::string p = BuildSystemPart(system);
    if (withUserHeader) {
        p += kUserHeader;
    }
    return p;
}

std::string BuildUserPart(const std::string & user, const std::string & assistantPrefix) {
    std::string p;
    p.reserve(user.size() + 64);
    p += user;
    p += "<|im_end|>\n";
    p += "<|im_start|>assistant\n";
    p += assistantPrefix;
    return p;
}

std::string BuildPrompt(const std::string & system, const std::string & user,
                        const std::string & assistantPrefix) {
    return BuildWarmPrefix(system, false) + kUserHeader + BuildUserPart(user, assistantPrefix);
}

// add_special + parse_special, exactly like nativeGenerate: the snapshot token
// ids have to be the same ids the full prompt tokenises to, or the prefix check
// would reject the block on every turn.
bool TokenizeAll(const llama_vocab * vocab, const std::string & text, std::vector<llama_token> * out) {
    const int n = -llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()),
                                  nullptr, 0, true, true);
    if (n <= 0) {
        return false;
    }
    out->resize(static_cast<size_t>(n));
    const int got = llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()),
                                   out->data(), n, true, true);
    return got > 0;
}

// cp.n_batch is 128; a batch wider than that would need a bigger compute buffer.
constexpr int32_t kPrefillChunk = 128;

// Feed `n` tokens starting at `pos0`, split into <=kPrefillChunk batches. Only
// the last token of each chunk asks for logits (n_outputs_max = 1), so prefilling
// a prefix costs no extra head matmuls. Returns false and fills `err` with the
// llama.cpp log tail on failure.
bool PrefillRange(llama_context * ctx, llama_batch_ext * batch,
                  const llama_token * tokens, int32_t n, llama_pos pos0, std::string * err) {
    for (int32_t off = 0; off < n; off += kPrefillChunk) {
        const int32_t cnt = std::min<int32_t>(kPrefillChunk, n - off);
        ClearLastLog();
        SetBatchTokens(batch, tokens + off, cnt, pos0 + off);
        if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            if (err != nullptr) {
                *err = TakeLastLog();
            }
            return false;
        }
    }
    return true;
}

// ---------------------------------------------------------------------------
// Warm KV snapshot (A9).
//
// Problem: on the Snapdragon 8 Elite one prefill token costs ~80 ms, and every
// turn re-computed the invariant ChatML system turn (~60-80 of the ~93 prompt
// tokens). Real-device baseline: prefill 7358/8576/9395 ms, first token the same
// because prefill dominates. The HarmonyOS build caches that prefix with
// llama_state_get_data/set_data and its prefill is 2870-3330 ms for the same
// model family; per-token it is actually *slower* (100 vs 80 ms/token), the
// difference is entirely the cached prefix.
//
// Why a whole state block instead of trimming the KV cache: Qwen3.5 is a hybrid
// model (attention KV + DeltaNet recurrent state, llama_memory_hybrid). The
// recurrent state cannot be truncated in the middle of the sequence
// (llama_memory_hybrid::seq_rm returns false as soon as the recurrent cache
// refuses), so a rollback to a prefix is impossible. A state block restore
// replaces both caches at once, which is exactly the operation we need.
//
// Why the per-sequence API (llama_state_seq_*) and not the whole context:
//   * llama_memory_recurrent::state_read_meta() calls seq_rm(dest_seq_id, -1, -1)
//     before it allocates, i.e. the restore itself clears this sequence; no
//     separate llama_memory_seq_rm is needed (and on a hybrid it would fail).
//   * it serialises only the cells that sequence owns, so the block scales with
//     the prefix length (~70 tokens) instead of n_ctx (2048 cells).
//
// Lifetime: nativeInit cannot build this, because the system prompt is an
// argument of nativeGenerate (it is the app's persona, not a bridge constant).
// So the block is built lazily by the first generate for a given system prompt
// and reused until the model, the context or the system prompt changes. The
// build turn is not wasted work: it ends with sequence 0 exactly at the snapshot
// position, so that turn continues from it instead of restoring it.
//
// Correctness rules, in order of importance:
//   1. never reuse a block whose token sequence does not match the prompt 1:1,
//   2. after a restore, verify the cache really holds the expected token range,
//   3. on any doubt, llama_memory_clear + full prefill (slow but correct).
// ---------------------------------------------------------------------------

enum WarmBuild {
    kWarmDisabled,  // "<model>.warm.txt" says off
    kWarmFailed,    // tokenize / prefill / state save failed -> full prefill, retry next turn
    kWarmReused,    // a block for this system prompt already exists; cache is NOT at it
    kWarmBuilt,     // block just captured; cache IS exactly at it
};

bool ReadSwitchFile(const std::string & path, const char * suffix, bool def) {
    FILE * f = fopen((path + suffix).c_str(), "r");
    if (f == nullptr) {
        return def;
    }
    bool out = def;
    char ov[16] = { 0 };
    if (fgets(ov, sizeof(ov), f) != nullptr) {
        const std::string o(ov);
        if (o.find("off") != std::string::npos) {
            out = false;
        } else if (o.find("on") != std::string::npos) {
            out = true;
        }
    }
    fclose(f);
    return out;
}

// Reads the raw switch file text (used for the multi-word "verify" value).
std::string ReadSwitchText(const std::string & path, const char * suffix) {
    FILE * f = fopen((path + suffix).c_str(), "r");
    if (f == nullptr) {
        return {};
    }
    char ov[64] = { 0 };
    std::string out;
    if (fgets(ov, sizeof(ov), f) != nullptr) {
        out = ov;
    }
    fclose(f);
    return out;
}

void DropWarmBlock() {
    std::vector<uint8_t>().swap(g_session.warmState);
    g_session.warmTokens.clear();
    g_session.warmSystem.clear();
}

// ---------------------------------------------------------------------------
// Warm block persistence.
//
// Why: the block itself is cheap to *restore* (5-7 ms measured on device) but
// expensive to *build* (one full prefill of the system turn: 34 s on the 4B
// with A12's 283-token system prompt). It is fully determined by the model, the
// context parameters and the system text, so it can survive a process restart.
//
// Layout: header | nTokens x uint32 token ids | stateBytes of llama state.
// The header carries every input the block depends on; a single mismatch means
// "rebuild", never "try anyway":
//   model size + mtime      - different file, or the same file replaced
//   n_ctx, kv level         - different context geometry
//   llama.cpp version hash  - a .so upgrade may change the state layout
//   system prompt hash      - different persona / prompt text
//   boundary flag           - the split point the block was captured at
//   ll(nTokens, stateBytes) - sizes are re-checked against the live context
//
// The write happens on a detached thread after the block is captured, so the
// user's first turn never waits for it; a half-written file is invisible
// because it goes to "<path>.tmp" and is renamed into place only when complete.
// ---------------------------------------------------------------------------
constexpr const char * kWarmFileMagic = "LVWK";
constexpr uint32_t kWarmFileVersion = 1;

struct WarmFileHeader {
    char     magic[4];
    uint32_t version;
    uint32_t headerBytes;
    uint32_t nTokens;
    uint32_t withUserHeader;
    uint32_t reserved0;
    uint64_t stateBytes;
    uint64_t modelBytes;
    int64_t  modelMtime;
    int32_t  nCtx;
    int32_t  kvLevel;
    uint64_t sysHash1;
    uint64_t sysHash2;
    uint64_t libVersionHash;
    // Checksum over (token ids ++ state bytes). Without it a silent bit flip of
    // the payload is undetectable: set_data would faithfully restore the
    // *corrupted* bytes and a memcmp against the file would then match. Found
    // the hard way on the emulator (4 KiB of zeros written into the payload
    // still produced verify equal=1).
    uint64_t payloadHash;
};

uint64_t Hash64Fnv(const void * data, size_t n, uint64_t seed = 1469598103934665603ULL) {
    const uint8_t * p = static_cast<const uint8_t *>(data);
    uint64_t h = seed;
    for (size_t i = 0; i < n; ++i) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

// Checksum of the payload exactly as it is laid out in the file.
uint64_t HashWarmPayload(const std::vector<llama_token> & tokens,
                         const std::vector<uint8_t> & state) {
    uint64_t h = 1469598103934665603ULL;
    if (!tokens.empty()) {
        h = Hash64Fnv(tokens.data(), tokens.size() * sizeof(llama_token), h);
    }
    if (!state.empty()) {
        h = Hash64Fnv(state.data(), state.size(), h);
    }
    return h;
}

// Second, independent hash so a 64-bit collision cannot silently accept a
// different system prompt.
uint64_t Hash64Alt(const void * data, size_t n) {
    const uint8_t * p = static_cast<const uint8_t *>(data);
    uint64_t h = 0xcbf29ce484222325ULL ^ 0x9e3779b97f4a7c15ULL;
    for (size_t i = 0; i < n; ++i) {
        h = (h ^ p[i]) * 0x100000001b3ULL;
        h ^= h >> 29;
    }
    return h;
}

std::string WarmCachePath(const std::string & modelPath) {
    return modelPath + ".warm.bin";
}

void FillWarmHeader(WarmFileHeader * h, const std::string & system, bool withUserHeader) {
    memset(h, 0, sizeof(*h));
    memcpy(h->magic, kWarmFileMagic, 4);
    h->version = kWarmFileVersion;
    h->headerBytes = sizeof(WarmFileHeader);
    h->nTokens = static_cast<uint32_t>(g_session.warmTokens.size());
    h->withUserHeader = withUserHeader ? 1u : 0u;
    h->stateBytes = g_session.warmState.size();
    h->modelBytes = static_cast<uint64_t>(g_session.modelBytes);
    h->modelMtime = static_cast<int64_t>(g_session.modelMtime);
    h->nCtx = g_session.nCtx;
    h->kvLevel = g_session.kvLevel;
    h->sysHash1 = Hash64Fnv(system.data(), system.size());
    h->sysHash2 = Hash64Alt(system.data(), system.size());
    h->libVersionHash = g_session.libVersionHash;
    h->payloadHash = HashWarmPayload(g_session.warmTokens, g_session.warmState);
}

// Write header + tokens + state through "<path>.tmp" -> rename. Runs on a
// detached thread: the payload is copied first, so nothing here may touch
// g_session (it can be freed while the write is in flight).
void WriteWarmBlockAsync(const std::string & cachePath, const WarmFileHeader & header,
                         std::vector<llama_token> tokens, std::vector<uint8_t> state,
                         const std::string & system, bool withUserHeader) {
    const int64_t t0 = ggml_time_us();
    std::thread([cachePath, header, tokens = std::move(tokens), state = std::move(state),
                 system, withUserHeader, t0]() {
        const std::string tmpPath = cachePath + ".tmp";
        FILE * f = fopen(tmpPath.c_str(), "wb");
        if (f == nullptr) {
            LogI("warm: cannot write %s (errno=%d), snapshot stays memory-only", tmpPath.c_str(),
                 errno);
            return;
        }
        const size_t wroteHeader = fwrite(&header, sizeof(header), 1, f);
        const size_t wroteTokens = tokens.empty() ? 1 : fwrite(tokens.data(), sizeof(llama_token),
                                                              tokens.size(), f);
        const size_t wroteState = state.empty() ? 1 : fwrite(state.data(), 1, state.size(), f);
        const bool ok = fflush(f) == 0 && wroteHeader == 1 && wroteTokens > 0 && wroteState == state.size();
        fclose(f);
        if (!ok) {
            unlink(tmpPath.c_str());
            LogI("warm: write of %s failed, snapshot stays memory-only", tmpPath.c_str());
            return;
        }
        if (rename(tmpPath.c_str(), cachePath.c_str()) != 0) {
            unlink(tmpPath.c_str());
            LogI("warm: rename of %s failed (errno=%d)", cachePath.c_str(), errno);
            return;
        }
        const long long ms = static_cast<long long>((ggml_time_us() - t0) / 1000);
        char sizeBuf[64];
        snprintf(sizeBuf, sizeof(sizeBuf), "%.1fMB", (sizeof(header) + tokens.size() * sizeof(llama_token) + state.size()) / 1048576.0);
        LogI("warm: saved %s tokens=%zu state=%zu bytes (%s) in %lldms (background) "
             "userhdr=%d system=%zu bytes",
             cachePath.c_str(), tokens.size(), state.size(), sizeBuf, ms,
             withUserHeader ? 1 : 0, system.size());
    }).detach();
}

// Load a block from disk into g_session if (and only if) every fingerprint
// field matches the live context. Returns true when g_session now holds a
// usable block; the caller still has to restore + verify it before trusting it.
bool TryLoadWarmBlock(const std::string & system, bool withUserHeader) {
    Session & s = g_session;
    const int64_t tLoad0 = ggml_time_us();
    const std::string cachePath = WarmCachePath(s.modelPath);
    FILE * f = fopen(cachePath.c_str(), "rb");
    if (f == nullptr) {
        return false;
    }
    WarmFileHeader h;
    if (fread(&h, sizeof(h), 1, f) != 1) {
        fclose(f);
        LogI("warm: %s is shorter than a header, ignoring", cachePath.c_str());
        return false;
    }
    WarmFileHeader want;
    FillWarmHeader(&want, system, withUserHeader);
    const bool magicOk = memcmp(h.magic, kWarmFileMagic, 4) == 0;
    const bool headerOk = magicOk && h.version == kWarmFileVersion &&
                          h.headerBytes == sizeof(WarmFileHeader);
    const bool fingerprintOk = headerOk && h.modelBytes == want.modelBytes &&
                               h.modelMtime == want.modelMtime && h.nCtx == want.nCtx &&
                               h.kvLevel == want.kvLevel && h.sysHash1 == want.sysHash1 &&
                               h.sysHash2 == want.sysHash2 &&
                               h.libVersionHash == want.libVersionHash &&
                               h.withUserHeader == want.withUserHeader;
    if (!fingerprintOk) {
        fclose(f);
        // Print per-field verdicts: "size=1 mtime=0" reads much faster than
        // dumping raw values on a phone screen.
        LogI("warm: %s rejected (magic=%d version=%d size=%d mtime=%d ctx=%d kv=%d "
             "system=%d lib=%d userhdr=%d), rebuilding",
             cachePath.c_str(), magicOk ? 1 : 0,
             h.version == kWarmFileVersion && h.headerBytes == sizeof(WarmFileHeader) ? 1 : 0,
             h.modelBytes == want.modelBytes ? 1 : 0,
             h.modelMtime == want.modelMtime ? 1 : 0,
             h.nCtx == want.nCtx ? 1 : 0, h.kvLevel == want.kvLevel ? 1 : 0,
             (h.sysHash1 == want.sysHash1 && h.sysHash2 == want.sysHash2) ? 1 : 0,
             h.libVersionHash == want.libVersionHash ? 1 : 0,
             h.withUserHeader == want.withUserHeader ? 1 : 0);
        return false;
    }
    if (h.nTokens == 0 || h.nTokens > (uint32_t) s.nCtx || h.stateBytes == 0) {
        fclose(f);
        LogI("warm: %s has implausible sizes (tokens=%u state=%llu), ignoring",
             cachePath.c_str(), h.nTokens, (unsigned long long) h.stateBytes);
        return false;
    }
    std::vector<llama_token> tokens(h.nTokens);
    if (fread(tokens.data(), sizeof(llama_token), tokens.size(), f) != tokens.size()) {
        fclose(f);
        LogI("warm: %s is truncated in its token list, ignoring", cachePath.c_str());
        return false;
    }
    std::vector<uint8_t> state(static_cast<size_t>(h.stateBytes));
    if (fread(state.data(), 1, state.size(), f) != state.size()) {
        fclose(f);
        LogI("warm: %s is truncated in its state payload, ignoring", cachePath.c_str());
        return false;
    }
    fclose(f);

    // Integrity of the payload itself: a truncated file is caught by the reads
    // above, a corrupted one only by this checksum.
    const uint64_t payloadHash = HashWarmPayload(tokens, state);
    if (payloadHash != h.payloadHash) {
        if (unlink(cachePath.c_str()) == 0) {
            LogI("warm: %s checksum mismatch (%llx/%llx), deleted it", cachePath.c_str(),
                 (unsigned long long) payloadHash, (unsigned long long) h.payloadHash);
        } else {
            LogI("warm: %s checksum mismatch, ignoring", cachePath.c_str());
        }
        return false;
    }

    s.warmTokens = std::move(tokens);
    s.warmState = std::move(state);
    s.warmSystem = system;
    s.warmUserHeader = withUserHeader;
    s.warmVerifyPending = true;   // prove it with one byte compare on first restore
    LogI("warm: loaded %zu tokens (%.2fMB) from %s in %lldms, checksum ok",
         s.warmTokens.size(), s.warmState.size() / 1048576.0, cachePath.c_str(),
         static_cast<long long>((ggml_time_us() - tLoad0) / 1000));
    return true;
}

// Remove "<model>.warm.bin" files whose model file no longer exists, so a
// deleted model cannot leave 20-200 MB behind.
void RemoveOrphanWarmCaches(const std::string & modelPath) {
    const size_t slash = modelPath.find_last_of('/');
    const std::string dir = (slash == std::string::npos) ? std::string(".")
                                                         : modelPath.substr(0, slash);
    const std::string self = WarmCachePath(modelPath);
    DIR * d = opendir(dir.c_str());
    if (d == nullptr) {
        return;
    }
    const std::string suffix = ".warm.bin";
    while (struct dirent * e = readdir(d)) {
        const std::string name(e->d_name);
        if (name.size() <= suffix.size() ||
            name.compare(name.size() - suffix.size(), suffix.size(), suffix) != 0) {
            continue;
        }
        const std::string cache = dir + "/" + name;
        if (cache == self) {
            continue;
        }
        const std::string model = cache.substr(0, cache.size() - suffix.size());
        struct stat st;
        if (stat(model.c_str(), &st) != 0) {
            if (unlink(cache.c_str()) == 0) {
                LogI("warm: removed orphan cache %s (model is gone)", cache.c_str());
            }
        }
    }
    closedir(d);
}

// Render text as a single log line so the exact prompt bytes can be compared
// with docs/assets/PERSONA_PORT.md section 2.4 (newlines shown as \n).
std::string EscapeForLog(const std::string & s) {
    std::string out;
    out.reserve(s.size() + 32);
    for (size_t i = 0; i < s.size(); ++i) {
        const char c = s[i];
        if (c == '\n') {
            out += "\\n";
        } else if (c == '\r') {
            out += "\\r";
        } else if (c == '\t') {
            out += "\\t";
        } else {
            out += c;
        }
    }
    return out;
}

// One-shot accounting of where the prompt tokens go. The fixed ChatML
// scaffolding is the floor of the per-turn prefill, so it has to be measurable
// instead of guessed: system turn (inside the snapshot, so free after turn 1),
// user header, "<|im_end|>\n", assistant header and the assistant prefix.
void LogPromptCostOnce(const llama_vocab * vocab, const std::string & system,
                       const std::string & prompt, int nPrompt) {
    auto count = [&](const std::string & text) {
        std::vector<llama_token> t;
        return TokenizeAll(vocab, text, &t) ? static_cast<int>(t.size()) : -1;
    };
    const int nSys     = count(BuildSystemPart(system));
    const int nUserHdr = count(kUserHeader);
    const int nImEndNl = count("<|im_end|>\n");
    const int nAsstHdr = count("<|im_start|>assistant\n");
    const int nThink   = count(AssistantPrefixFor(g_session.thinkMode));
    LogI("prompt cost: system_block=%d user_header=%d im_end_nl=%d asst_header=%d "
         "think(%s)=%d | fixed_per_turn=%d prompt=%d",
         nSys, nUserHdr, nImEndNl, nAsstHdr, AssistantPrefixName(g_session.thinkMode),
         nThink, nUserHdr + nImEndNl + nAsstHdr + nThink, nPrompt);
    LogI("prompt bytes: <<<%s>>>", EscapeForLog(prompt).c_str());
}

// Capture (or reuse) the block for `system`. On kWarmBuilt sequence 0 holds
// exactly warmTokens at positions 0..n-1.
//
// withUserHeader extends the block by the constant "<|im_start|>user\n" that
// opens the user message: the bytes are the same either way (the prompt is
// assembled from the same pieces), only the split point moves, and the tail
// prefill then starts at "{user}" instead of at the header. It is not
// unconditional because the last prefix byte is a bare "\n" that can merge with
// the first byte of the user text, which would change the token ids at the
// boundary; the caller detects that with the 1:1 prefix check and comes back
// with withUserHeader=false (see warmExtBroken).
WarmBuild EnsureWarmSnapshotLocked(const std::string & system, bool withUserHeader) {
    Session & s = g_session;
    if (!s.warmOn) {
        return kWarmDisabled;
    }
    if (!s.warmState.empty() && s.warmSystem == system && s.warmUserHeader == withUserHeader) {
        return kWarmReused;
    }
    // First turn, a different boundary or the system prompt changed (persona
    // switch): rebuild. The old block is released first, it is useless from
    // here on.
    DropWarmBlock();

    // A previous process may have paid for this prefill already: a matching
    // block on disk turns the first turn after a cold start from a 34 s build
    // into a 5 ms restore. Fingerprints are checked inside TryLoadWarmBlock.
    if (TryLoadWarmBlock(system, withUserHeader)) {
        return kWarmReused;   // caller restores (and byte-verifies) it
    }

    std::vector<llama_token> sysTokens;
    if (!TokenizeAll(s.vocab, BuildWarmPrefix(system, withUserHeader), &sysTokens) ||
        sysTokens.empty()) {
        LogI("warm: tokenize of the prefix failed, staying on full prefill");
        return kWarmFailed;
    }
    const int32_t nSys = static_cast<int32_t>(sysTokens.size());
    if (nSys + 8 >= s.nCtx) {   // leave room for at least a short user turn
        LogI("warm: prefix too long (%d tokens of n_ctx=%d), staying on full prefill",
             nSys, s.nCtx);
        return kWarmFailed;
    }

    const long rss0 = RssMb();
    const int64_t t0 = ggml_time_us();
    llama_memory_clear(llama_get_memory(s.ctx), true);
    std::string err;
    if (!PrefillRange(s.ctx, s.batch, sysTokens.data(), nSys, 0, &err)) {
        LogI("warm: prefill of the system part failed, staying on full prefill: %s", err.c_str());
        llama_memory_clear(llama_get_memory(s.ctx), true);
        return kWarmFailed;
    }
    const int64_t tPrefill = ggml_time_us();

    const size_t size = llama_state_seq_get_size(s.ctx, 0);
    if (size == 0) {
        LogI("warm: llama_state_seq_get_size returned 0, staying on full prefill");
        llama_memory_clear(llama_get_memory(s.ctx), true);
        return kWarmFailed;
    }
    s.warmTokens = sysTokens;
    s.warmState.resize(size);
    const size_t got = llama_state_seq_get_data(s.ctx, s.warmState.data(), size, 0);
    if (got != size) {
        LogI("warm: llama_state_seq_get_data returned %zu of %zu bytes", got, size);
        DropWarmBlock();
        llama_memory_clear(llama_get_memory(s.ctx), true);
        return kWarmFailed;
    }
    s.warmSystem = system;
    s.warmUserHeader = withUserHeader;

    const int64_t t1 = ggml_time_us();
    LogI("warm: built tokens=%d state=%zu bytes (%.2fMB) userhdr=%d prefill=%lldms "
         "save=%lldms rss=%ldMB (+%ldMB)",
         nSys, size, size / 1048576.0, withUserHeader ? 1 : 0,
         static_cast<long long>((tPrefill - t0) / 1000),
         static_cast<long long>((t1 - tPrefill) / 1000),
         RssMb(), RssMb() - rss0);

    // Persist it so the next cold start skips this prefill. The payload is
    // copied into the worker thread, the caller (and the user's first turn)
    // never waits for the disk.
    {
        WarmFileHeader header;
        FillWarmHeader(&header, system, withUserHeader);
        WriteWarmBlockAsync(WarmCachePath(s.modelPath), header, s.warmTokens, s.warmState,
                            system, withUserHeader);
    }
    return kWarmBuilt;
}

// Restore sequence 0 to the block and verify that the restore actually landed.
//
// ---------------------------------------------------------------------------
// What "landed" means on this model, and why the first version of this check
// was wrong (real-device log: "restore verification failed (tokens=71
// pos=70..70 want=70)" on every turn, which silently turned the fast path into
// a full prefill):
//
// Qwen3.5 is a hybrid memory: attention KV + DeltaNet recurrent state
// (llama_memory_hybrid). Two properties of that memory make [0, warmLen) the
// WRONG expectation for seq_pos_min():
//
//   1. llama_memory_hybrid::seq_pos_min() = max(attn_min, recr_min), and
//      seq_pos_max() = min(attn_max, recr_max)  (llama-memory-hybrid.cpp:175-183).
//      So the hybrid minimum is dominated by whichever half has the larger
//      minimum - the recurrent half.
//
//   2. The recurrent cache keeps ONE cell per ubatch, not one per token:
//      "each cache cell can store the state for a whole sequence"
//      (llama-memory-recurrent.cpp:565-568, find_slot() only ever allocates
//      seq_meta.tail). That is inherent to a recurrent state: the state after
//      token N already summarises tokens 0..N, keeping the earlier states would
//      mean n_ctx copies of the state per sequence. state_write() therefore
//      serialises exactly one cell for the prefix, at the last token's pos.
//
//   Conclusion: after a *correct* restore of a 71-token prefix the cache is
//   {attention: cells 0..70} + {recurrent: one cell at pos 70}, and the hybrid
//   seq_pos_min() is 70 - not 0. Requiring pmin == 0 was my bug; it rejected
//   every restore. Do not "fix" that by comparing against warmLen-1 either:
//   for a pure-attention model pmin would be 0, so only a model-agnostic
//   criterion is safe.
//
// ---------------------------------------------------------------------------
// The checks below, cheapest first, are what actually separates "restored" from
// "restored nothing":
//
//   a. llama_state_seq_set_data() returns exactly the block size. A short or
//      failed read reports a smaller number (llama-context.cpp:3869-3901 throws
//      and returns 0 on any inconsistency), so a partial restore is caught here.
//   b. seq_pos_max() == warmLen-1. This is the position the next prefill batch
//      must start at, and M-RoPE only accepts increasing positions. A restore
//      that did nothing leaves the previous turn's max (93+ tokens, i.e. > 0)
//      or -1 on an empty cache - both differ from warmLen-1.
//   c. seq_pos_min() >= 0: sequence 0 is not empty (it equals the recurrent
//      tail pos on a hybrid model, see above; 0 on a pure-attention model).
//   d. re-serialising sequence 0 yields the same byte count as the block, i.e.
//      the *shape* of what is in the cache now (attention cells per layer +
//      recurrent cells) matches what was saved. llama_state_seq_get_size() only
//      counts bytes - llama_io_write_dummy::write() is a no-op
//      (llama-context.cpp:3265-3275) - so it costs microseconds, unlike a
//      second 51 MB round trip, and it would catch a restore that silently
//      dropped cells.
//
// If any check fails: drop the whole cache and let the caller do a full prefill.
// Slow but correct, and the stats line says warm=fallback.
// ---------------------------------------------------------------------------
bool RestoreWarmSnapshotLocked(std::string * why) {
    Session & s = g_session;
    if (s.warmState.empty() || s.warmTokens.empty()) {
        *why = "empty";
        return false;
    }
    const int64_t tRestore0 = ggml_time_us();
    const size_t size = s.warmState.size();
    const size_t got = llama_state_seq_set_data(s.ctx, s.warmState.data(), size, 0);
    if (got != size) {
        LogI("warm: llama_state_seq_set_data returned %zu of %zu bytes", got, size);
        llama_memory_clear(llama_get_memory(s.ctx), true);
        *why = "set_data";
        return false;
    }
    llama_memory_t mem = llama_get_memory(s.ctx);
    const llama_pos pmin = llama_memory_seq_pos_min(mem, 0);
    const llama_pos pmax = llama_memory_seq_pos_max(mem, 0);
    const llama_pos want = static_cast<llama_pos>(s.warmTokens.size()) - 1;
    const size_t sizeAfter = llama_state_seq_get_size(s.ctx, 0);
    if (pmax != want || pmin < 0 || sizeAfter != size) {
        LogI("warm: restore verification failed (tokens=%zu pos=%d..%d want=%d "
             "bytes=%zu/%zu), falling back to full prefill",
             s.warmTokens.size(), static_cast<int>(pmin), static_cast<int>(pmax),
             static_cast<int>(want), sizeAfter, size);
        llama_memory_clear(mem, true);
        *why = "verify";
        return false;
    }
    LogI("warm: restored tokens=%zu pos=%d..%d bytes=%zu (verified) in %lldms",
         s.warmTokens.size(), static_cast<int>(pmin), static_cast<int>(pmax), size,
         static_cast<long long>((ggml_time_us() - tRestore0) / 1000));

    // Strongest form of the check: serialise the sequence again and compare it
    // with the block byte for byte. If the bytes match, the KV cache and the
    // recurrent state are identical to the moment the block was captured, so
    // decoding on top of it is the same computation as decoding after a full
    // prefill - not merely "similar".
    //
    // It runs when "<model>.warm.txt" says "verify" (every turn, for debugging)
    // and always once for a block that came from disk (warmVerifyPending): a
    // file on flash is exactly the thing that can be silently corrupted, and a
    // single memcmp proves the restored cache, not just its size.
    if (s.warmVerify || s.warmVerifyPending) {
        const bool fromDisk = s.warmVerifyPending;
        std::vector<uint8_t> again(size);
        const size_t got2 = llama_state_seq_get_data(s.ctx, again.data(), size, 0);
        const bool eq = (got2 == size) && std::memcmp(again.data(), s.warmState.data(), size) == 0;
        LogI("warm: verify(%s) bytes=%zu/%zu equal=%d", fromDisk ? "disk" : "on", got2, size,
             eq ? 1 : 0);
        s.warmVerifyPending = false;
        if (!eq) {
            llama_memory_clear(mem, true);
            if (fromDisk) {
                // Do not keep reloading a corrupt file on every start.
                const std::string cachePath = WarmCachePath(s.modelPath);
                if (unlink(cachePath.c_str()) == 0) {
                    LogI("warm: deleted corrupt cache %s, rebuilding", cachePath.c_str());
                }
            }
            *why = "verify-bytes";
            return false;
        }
    }
    return true;
}

} // namespace


// ---------------------------------------------------------------------------
// nativeInit(modelPath, nCtx, nThreads) -> "" on success, else human readable
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeInit(
        JNIEnv * env, jobject /* thiz */, jstring jpath, jint jctx, jint jthreads) {
    EnsureBackend();

    const std::string path = FromJString(env, jpath);
    std::lock_guard<std::mutex> lk(g_session.run_mtx);
    FreeLocked();
    ClearLastLog();

    // ---- readable? ----
    FILE * f = fopen(path.c_str(), "rb");
    if (f == nullptr) {
        return ToJString(env, "模型文件打不开（unreadable）: " + path +
                              "\n检查文件是否存在、是否在应用自己的外部目录下。");
    }
    long sz = -1;
    if (fseek(f, 0, SEEK_END) == 0) {
        sz = ftell(f);
    }
    fclose(f);
    if (sz <= 0) {
        return ToJString(env, "模型文件长度为 0 或不可读: " + path);
    }
    g_session.modelBytes = sz;

    // Identity of the model file for the warm-cache fingerprint: size plus
    // mtime, so both "different model" and "same name, replaced file" rebuild.
    {
        struct stat st;
        if (stat(path.c_str(), &st) == 0) {
            g_session.modelMtime = static_cast<uint64_t>(st.st_mtime);
        }
    }
    // Any .so upgrade can change the state layout; fold the version in.
    {
        const char * ver = llama_version();
        g_session.libVersionHash = Hash64Fnv(ver != nullptr ? ver : "", ver != nullptr ? strlen(ver) : 0);
    }

    // ---- model params: inherited, including the repack rule ----
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;   // CPU only: no usable GPU backend on Android today

    // use_extra_bufts repacks Q4_K/Q6_K weights into a *second* copy
    // (malloc, ~= the GGUF size). Q3_K gains nothing from it. Auto rule from
    // the HarmonyOS build: small models (< 1.7 GB) get it, big ones do not.
    // Override file is "<full model path>.repack.txt" containing on/off.
    constexpr long kRepackMaxBytes = 1700L * 1024 * 1024;
    bool allowRepack = (sz > 0 && sz < kRepackMaxBytes);
    {
        const std::string flagPath = path + ".repack.txt";
        char ov[16] = { 0 };
        FILE * rf = fopen(flagPath.c_str(), "r");
        if (rf != nullptr) {
            if (fgets(ov, sizeof(ov), rf) != nullptr) {
                const std::string o(ov);
                if (o.find("off") != std::string::npos) {
                    allowRepack = false;
                } else if (o.find("on") != std::string::npos) {
                    allowRepack = true;
                }
            }
            fclose(rf);
        }
    }
    mp.use_extra_bufts = allowRepack;

    // Warm KV snapshot switch, same file convention as the repack flag:
    // "<model>.warm.txt" containing "off" disables the fast path (default on),
    // containing "verify" additionally memcmps every restore against the block.
    // Read here so a field test only needs `adb shell echo off > ...warm.txt`
    // plus an app restart, never a rebuild.
    g_session.warmOn = ReadSwitchFile(path, ".warm.txt", true);
    {
        const std::string flagText = ReadSwitchText(path, ".warm.txt");
        g_session.warmVerify = flagText.find("verify") != std::string::npos;
        if (g_session.warmVerify) {
            LogI("warm: verify mode ON (every restore is byte-compared with the block)");
        }
        // "noheader" pins the snapshot to the system-turn boundary, i.e. the
        // pre-A9 behaviour of paying for "<|im_start|>user\n" every turn. It
        // exists to A/B the boundary, not for production.
        g_session.warmExtBroken = flagText.find("noheader") != std::string::npos;
        if (g_session.warmExtBroken) {
            LogI("warm: user-header boundary disabled (noheader), system-only snapshot");
        }
    }

    // Assistant-prefix A/B switch: "<model>.think.txt" = "full" (default),
    // "none" or "bare". See AssistantPrefixFor().
    {
        const std::string t = ReadSwitchText(path, ".think.txt");
        if (t.find("none") != std::string::npos) {
            g_session.thinkMode = 1;
        } else if (t.find("bare") != std::string::npos) {
            g_session.thinkMode = 2;
        } else {
            g_session.thinkMode = 0;
        }
    }

    const int nCtx = (jctx > 0) ? static_cast<int>(jctx) : kDefaultCtx;
    int nThreads = (jthreads > 0) ? static_cast<int>(jthreads) : kDefaultThreads;
    if (nThreads > 8) {
        nThreads = 8;
    }

    LogI("init: model=%s size=%.1fMB n_ctx=%d n_threads=%d n_batch=128 n_ubatch=256 "
         "n_outputs_max=1 flash_attn=on kv=Q8_0 repack=%s warm=%s think=%s",
         path.c_str(), sz / 1048576.0, nCtx, nThreads, allowRepack ? "on" : "off",
         g_session.warmOn ? "on" : "off", AssistantPrefixName(g_session.thinkMode));

    const long rssBefore = RssMb();
    llama_model * model = llama_model_load_from_file(path.c_str(), mp);
    if (model == nullptr) {
        const std::string tail = TakeLastLog();
        LogI("init FAILED: model load");
        return ToJString(env, "llama_model_load_from_file 失败（不是 GGUF 或与当前 llama.cpp 不兼容）\n" + tail);
    }
    {
        char descBuf[256] = { 0 };
        llama_model_desc(model, descBuf, sizeof(descBuf));
        LogI("model loaded: rss=%ldMB (+%ldMB) desc=%s", RssMb(), RssMb() - rssBefore, descBuf);
    }

    // ---- context params: inherited, with the 3-level KV fallback ----
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx          = nCtx;
    cp.n_batch        = 128;
    cp.n_ubatch       = 256;
    cp.n_outputs_max  = 1;
    cp.n_threads      = nThreads;
    cp.n_threads_batch = nThreads;
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    cp.type_k = GGML_TYPE_Q8_0;
    cp.type_v = GGML_TYPE_Q8_0;

    llama_context * ctx = llama_init_from_model(model, cp);
    const char * kvLevel = "Q8_0";
    int kvLevelId = 0;
    if (ctx == nullptr) {
        // Some backends refuse quantised KV: fall back to F16, keeping FA on.
        cp.type_k = GGML_TYPE_F16;
        cp.type_v = GGML_TYPE_F16;
        ctx = llama_init_from_model(model, cp);
        kvLevel = "F16";
        kvLevelId = 1;
    }
    if (ctx == nullptr) {
        // Last resort: whatever the defaults are. Usability beats speed.
        llama_context_params plain = llama_context_default_params();
        plain.n_ctx           = nCtx;
        plain.n_batch         = 128;
        plain.n_ubatch        = 256;
        plain.n_outputs_max   = 1;
        plain.n_threads       = nThreads;
        plain.n_threads_batch = nThreads;
        ctx = llama_init_from_model(model, plain);
        kvLevel = "default";
        kvLevelId = 2;
    }
    if (ctx == nullptr) {
        const std::string tail = TakeLastLog();
        llama_model_free(model);
        LogI("init FAILED: context");
        return ToJString(env, "llama_init_from_model 失败（连默认参数也不行）\n" + tail);
    }

    const llama_vocab * vocab = llama_model_get_vocab(model);
    const int32_t nVocab = llama_vocab_n_tokens(vocab);

    auto sp = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sp);
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(nVocab, 96, 1.3f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.75f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    llama_batch_ext * batch = llama_batch_ext_init(ctx);
    if (batch == nullptr) {
        llama_sampler_free(smpl);
        llama_free(ctx);
        llama_model_free(model);
        return ToJString(env, "llama_batch_ext_init 失败");
    }

    g_session.model   = model;
    g_session.ctx     = ctx;
    g_session.vocab   = vocab;
    g_session.smpl    = smpl;
    g_session.batch   = batch;
    g_session.nCtx    = nCtx;
    g_session.nThreads = nThreads;
    g_session.repack  = allowRepack;
    g_session.modelPath = path;
    g_session.kvLevel = kvLevelId;

    // Drop warm caches whose model file is gone before we consider using ours.
    if (g_session.warmOn) {
        RemoveOrphanWarmCaches(path);
        LogI("warm: cache path %s", WarmCachePath(path).c_str());
    }

    char desc[256] = { 0 };
    llama_model_desc(model, desc, sizeof(desc));
    const uint64_t nParams = llama_model_n_params(model);
    char info[512];
    snprintf(info, sizeof(info),
             "%s | params=%.2fB | file=%.0fMB | kv=%s | repack=%s | threads=%d | warm=%s",
             desc, nParams / 1e9, sz / 1048576.0, kvLevel, allowRepack ? "on" : "off",
             nThreads, g_session.warmOn ? "on" : "off");
    g_session.modelInfo = info;

    {
        std::lock_guard<std::mutex> lk2(g_session.pub_mtx);
        g_session.partialDone = true;
        g_session.stats = "loaded";
    }
    LogI("context ready: kv=%s rss=%ldMB", kvLevel, RssMb());
    LogI("model info: %s", info);
    return ToJString(env, "");
}

extern "C" JNIEXPORT void JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeFree(JNIEnv * /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> lk(g_session.run_mtx);
    if (g_session.ctx != nullptr) {
        LogI("free: rss before=%ldMB", RssMb());
    }
    FreeLocked();
}

// ---------------------------------------------------------------------------
// nativeGenerate(system, user, maxTokens) -> "" on success, else error text.
// Blocking; must be called from a worker thread.
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeGenerate(
        JNIEnv * env, jobject /* thiz */, jstring jsystem, jstring juser, jint jmax) {
    const std::string system = FromJString(env, jsystem);
    const std::string user   = FromJString(env, juser);

    // Inherited clamp: a missing / insane argument falls back to 64.
    int maxTokens = static_cast<int>(jmax);
    if (maxTokens <= 0 || maxTokens > 128) {
        maxTokens = 64;
    }

    std::lock_guard<std::mutex> lk(g_session.run_mtx);
    if (g_session.ctx == nullptr) {
        return ToJString(env, "模型未加载，先调用 nativeInit");
    }

    {
        std::lock_guard<std::mutex> lk2(g_session.pub_mtx);
        if (g_session.busy) {
            return ToJString(env, "上一次生成还没结束（nativeGenerate 不许并发）");
        }
        g_session.busy = true;
        g_session.partial.clear();
        g_session.partialDone = false;
    }
    g_session.stop.store(false);

    struct BusyGuard {
        ~BusyGuard() {
            std::lock_guard<std::mutex> lk(g_session.pub_mtx);
            g_session.busy = false;
            g_session.partialDone = true;
        }
    } busyGuard;

    const std::string assistantPrefix = AssistantPrefixFor(g_session.thinkMode);
    const std::string prompt = BuildPrompt(system, user, assistantPrefix);

    // ---- tokenize (add_special + parse_special, same as the HarmonyOS build) ----
    const int nPrompt = -llama_tokenize(g_session.vocab, prompt.c_str(),
                                        static_cast<int32_t>(prompt.size()),
                                        nullptr, 0, true, true);
    if (nPrompt <= 0) {
        return ToJString(env, "tokenize 失败（prompt 为空？）");
    }
    std::vector<llama_token> tokens(static_cast<size_t>(nPrompt));
    if (llama_tokenize(g_session.vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                       tokens.data(), nPrompt, true, true) < 0) {
        return ToJString(env, "tokenize 失败（第二次调用返回负值）");
    }
    LogI("generate: promptTokens=%d maxTokens=%d chars=%zu", nPrompt, maxTokens, prompt.size());
    if (!g_session.breakdownLogged) {
        g_session.breakdownLogged = true;
        LogPromptCostOnce(g_session.vocab, system, prompt, nPrompt);
    }

    // ---- pick the cheapest *correct* prefill path for this turn ------------
    // The invariant ChatML system turn is kept as a context state block; the
    // rest of the prompt (this turn's user message + the assistant prefix) is
    // prefilled on top of it. Any doubt about the block -> full prefill.
    //
    // Everything this block costs (building the block on the first turn,
    // restoring it on every later turn, verifying it) is measured and reported
    // as part of the turn: a prefill number that excluded the restore would
    // understate first-token latency by exactly the thing we added.
    const int64_t tPrep0 = ggml_time_us();
    llama_memory_t mem = llama_get_memory(g_session.ctx);
    int32_t nReuse = 0;
    const char * warmTag = "off";
    bool needFull = true;

    // A block is only valid for the token sequence it was captured from: every
    // prompt token it covers must match one for one (PERSONA_PORT.md §2.5).
    auto prefixMatches = [&]() {
        const int32_t n = static_cast<int32_t>(g_session.warmTokens.size());
        if (n <= 0 || nPrompt <= n) {
            return false;
        }
        for (int32_t i = 0; i < n; ++i) {
            if (tokens[i] != g_session.warmTokens[i]) {
                return false;
            }
        }
        return true;
    };

    if (g_session.warmOn) {
        if (nPrompt >= g_session.nCtx) {
            warmTag = "toolong";       // cannot even fit the full prompt; no reuse
        } else {
            // Prefer the boundary that also covers "<|im_start|>user\n": it takes
            // that header out of every turn's prefill. The caller has no way to
            // know in advance whether the "\n" before the user text merges with
            // it, so this is discovered once per context and remembered.
            const bool wantUserHeader = !g_session.warmExtBroken;
            WarmBuild built = EnsureWarmSnapshotLocked(system, wantUserHeader);
            if (built != kWarmDisabled && !prefixMatches() && wantUserHeader) {
                // The extra header did not survive tokenisation next to this
                // turn's text (e.g. "\n" merged with the first user character).
                // Retry once with the system-only boundary and stay on it.
                LogI("warm: header boundary mismatch, switching to the system-only boundary");
                g_session.warmExtBroken = true;
                DropWarmBlock();
                built = EnsureWarmSnapshotLocked(system, false);
            }
            if (built == kWarmDisabled) {
                warmTag = "off";
            } else if (built == kWarmFailed || !prefixMatches()) {
                // No block (build failed / prefix diverged) -> full prefill.
                warmTag = "fallback";
                if (built == kWarmReused) {
                    DropWarmBlock();   // do not retry a block that does not fit
                }
            } else if (built == kWarmBuilt) {
                // The build above left sequence 0 exactly at the block.
                nReuse = static_cast<int32_t>(g_session.warmTokens.size());
                warmTag = "build";
                needFull = false;
            } else {
                std::string why;
                if (RestoreWarmSnapshotLocked(&why)) {
                    nReuse = static_cast<int32_t>(g_session.warmTokens.size());
                    warmTag = "snapshot";
                    needFull = false;
                } else {
                    warmTag = "fallback";
                }
            }
        }
    }

    llama_sampler_reset(g_session.smpl);

    // Build (first turn) or restore (later turns) cost of the block.
    const int64_t prepUs = ggml_time_us() - tPrep0;

    int32_t nTokens = nPrompt;
    if (needFull) {
        llama_memory_clear(mem, true);
        SetBatchTokens(g_session.batch, tokens.data(), nPrompt, 0);
    } else {
        // Continue right after the block: positions [nReuse, nPrompt) are new,
        // and the next decode sample is the first assistant token.
        SetBatchTokens(g_session.batch, tokens.data() + nReuse, nPrompt - nReuse, nReuse);
        nTokens = nPrompt - nReuse;
    }
    LogI("generate: prefill path=%s reused=%d/%d new=%d", warmTag, nReuse, nPrompt, nTokens);

    std::string output;
    int  nGenerated = 0;
    int64_t prefillUs = 0;
    int64_t decodeUs  = 0;
    int64_t firstUs   = 0;
    bool    earlyStop = false;
    const int64_t tAll0 = ggml_time_us();

    // n_ctx and the loop bound are the same variable on purpose: the HarmonyOS
    // build had "< 2048" hard-coded next to cp.n_ctx = 2048 and warned that the
    // two must never drift. Here they cannot.
    for (int nPos = nReuse; nPos + nTokens < g_session.nCtx && nGenerated < maxTokens; ) {
        const int64_t tStep0 = ggml_time_us();
        ClearLastLog();
        if (llama_process(g_session.ctx, LLAMA_PROCESS_TYPE_DECODE, g_session.batch) != 0) {
            const std::string tail = TakeLastLog();
            return ToJString(env, "llama_process 失败\n" + tail);
        }
        nPos += nTokens;
        const int64_t tStep1 = ggml_time_us();
        if (nGenerated == 0) {
            // includes the prefill of the prompt, plus the block build when this
            // turn was the one that captured it
            prefillUs = prepUs + (tStep1 - tAll0);
        } else {
            const int64_t dt = tStep1 - tStep0;
            // Guard against a non-monotonic clock: a negative accumulator used
            // to print astronomical values in the HarmonyOS build.
            if (dt > 0 && dt < 60000000LL) {
                decodeUs += dt;
            }
        }

        const llama_token tok = llama_sampler_sample(g_session.smpl, g_session.ctx, -1);
        if (llama_vocab_is_eog(g_session.vocab, tok)) {
            break;
        }
        char buf[256];
        const int np = llama_token_to_piece(g_session.vocab, tok, buf, sizeof(buf), 0, true);
        if (np > 0) {
            output.append(buf, static_cast<size_t>(np));
            if (firstUs == 0) {
                firstUs = prepUs + (ggml_time_us() - tAll0);
            }
            // Publish "1|text": a polling reader sees every token boundary.
            // The reader never blocks the decoder for longer than a memcpy.
            std::lock_guard<std::mutex> lk2(g_session.pub_mtx);
            g_session.partial = output;
        }
        ++nGenerated;

        // Stop once the bilingual answer is complete: everything after the
        // first sentence of the Chinese half is discarded by the reply parser,
        // so dropping it changes no output byte (see napi_init.cpp).
        if (ShouldStopBilingual(output)) {
            earlyStop = true;
            break;
        }
        if (g_session.stop.load()) {
            break;
        }

        SetBatchTokens(g_session.batch, &tok, 1, nPos);
        nTokens = 1;
    }

    {
        const int64_t totalUs = prepUs + (ggml_time_us() - tAll0);
        const long long decodePerTok = (nGenerated > 1)
                ? static_cast<long long>(decodeUs / 1000 / (nGenerated - 1)) : 0;
        char sbuf[384];
        // warm= is the prefill path this turn actually took, reuse= how many
        // prompt tokens came from the snapshot:
        //   build    : block captured on this turn (first turn for this system)
        //   snapshot : block restored and verified, only the new tokens prefilled
        //   fallback : block unusable / restore failed -> full prefill (correct)
        //   off      : disabled by "<model>.warm.txt"
        snprintf(sbuf, sizeof(sbuf),
                 "prefill=%lldms decode=%lldms/token first=%lldms n=%d prompt=%d reuse=%d "
                 "total=%lldms rss=%ldMB early=%d warm=%s",
                 static_cast<long long>(prefillUs / 1000), decodePerTok,
                 static_cast<long long>(firstUs / 1000), nGenerated, nPrompt, nReuse,
                 static_cast<long long>(totalUs / 1000), RssMb(), earlyStop ? 1 : 0,
                 warmTag);
        std::lock_guard<std::mutex> lk2(g_session.pub_mtx);
        g_session.stats = sbuf;
        g_session.partial = output;
    }
    LogI("generate done: %s", g_session.stats.c_str());
    LogI("generate raw output: <<<%s>>>", output.c_str());
    return ToJString(env, "");
}

// Streaming read: "<done>|<text>", done=1 while generating, 0 when finished.
// The 0=done convention is inherited on purpose: downstream code depends on it.
extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativePartial(JNIEnv * env, jobject /* thiz */) {
    std::string snapshot;
    bool done = true;
    {
        std::lock_guard<std::mutex> lk(g_session.pub_mtx);
        snapshot = g_session.partial;
        done = g_session.partialDone;
    }
    return ToJString(env, std::string(done ? "0|" : "1|") + snapshot);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeStats(JNIEnv * env, jobject /* thiz */) {
    std::lock_guard<std::mutex> lk(g_session.pub_mtx);
    return ToJString(env, g_session.stats);
}

extern "C" JNIEXPORT void JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeStop(JNIEnv * /* env */, jobject /* thiz */) {
    g_session.stop.store(true);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeRssMb(JNIEnv * /* env */, jobject /* thiz */) {
    return static_cast<jint>(RssMb());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeModelInfo(JNIEnv * env, jobject /* thiz */) {
    std::lock_guard<std::mutex> lk(g_session.run_mtx);
    return ToJString(env, g_session.modelInfo);
}

// ---------------------------------------------------------------------------
// Build / backend introspection (kept from the skeleton, unchanged behaviour).
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeGetVersion(JNIEnv * env, jobject /* thiz */) {
    const char * version = llama_version();
    return ToJString(env, version != nullptr ? std::string(version) : std::string("unknown"));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_livetts_android_nativellama_LlamaNative_nativeGetSystemInfo(JNIEnv * env, jobject /* thiz */) {
    std::string info;
    try {
        EnsureBackend();
        const char * raw = llama_print_system_info();
        info = raw != nullptr ? std::string(raw) : std::string("unavailable");
    } catch (...) {
        info = "unavailable (exception while probing backends)";
    }
    return ToJString(env, info);
}
