package com.livetts.android.tts

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Per-stage timings, in wall-clock milliseconds. */
data class SynthesisTiming(
    val g2pMs: Long,
    val text2DurMs: Long,
    val alignMs: Long,
    val mel2WavMs: Long,
    val totalMs: Long,
)

/** Everything one utterance produced, including the ids, for logging and tests. */
class SynthesisResult(
    val text: String,
    val normalized: String,
    val phonemes: String,
    val ids: IntArray,
    val tokens: Int,
    val frames: Int,
    val pcm: FloatArray,
    val timing: SynthesisTiming,
    val note: String,
    val usedShortInputFallback: Boolean,
) {
    val isEmptyUnderstoodAsNoAudio: Boolean
        get() = pcm.isEmpty()

    val durationSeconds: Double
        get() = pcm.size.toDouble() / TtsConfig.SAMPLE_RATE

    companion object {
        fun empty(text: String, normalized: String, note: String): SynthesisResult =
            SynthesisResult(
                text = text,
                normalized = normalized,
                phonemes = "",
                ids = IntArray(0),
                tokens = 0,
                frames = 0,
                pcm = FloatArray(0),
                timing = SynthesisTiming(0, 0, 0, 0, 0),
                note = note,
                usedShortInputFallback = false,
            )
    }
}

/**
 * Facade: text -> audio, one utterance at a time, playback blocks until done.
 *
 * Serialisation: every public operation is submitted to a single-thread executor.
 * That is the Android equivalent of the HarmonyOS `speakChain` (queue, never
 * drop), and it also keeps `OrtSession.run()` off the main thread. ORT sessions
 * are reused; the executor exists so two callers can never drive the same session
 * concurrently (SPEC section 9 pitfall 6).
 *
 * `say()` synthesises the whole string in one model call, matching
 * `probe\run_tts.py`. `saySentences()` is the streaming-oriented variant:
 * TtsText.split() + GAP_MS silence between chunks, also played as one block.
 */
class TtsEngine private constructor(
    private val context: Context,
    private val meta: VitsMeta,
    private val config: TtsRuntimeConfig,
    private val g2p: G2P,
    private val onnx: OnnxTts,
    /** Card voice (`.ms` via MindSpore Lite). null = the built-in ONNX voice. */
    private val card: CardVoice?,
    private val audio: AudioOut,
) : AutoCloseable {

    private val worker: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "livetts-tts").apply { priority = Thread.NORM_PRIORITY - 1 }
        }

    private var g2pCardKey: String? = "<unconfigured>"
    private val closed = AtomicBoolean(false)

    companion object {
        /**
         * Loads meta.json + both G2P dictionaries and prepares (but does not open)
         * the ONNX sessions. Call [warmUp] on a background thread to pay the
         * 115 MB session-load cost before the first sentence.
         */
        fun create(
            context: Context,
            runtime: TtsRuntimeConfig = TtsRuntimeConfig(),
            audioOut: AudioOut? = null,
            /**
             * Character-card voice directory (contains `meta.json`, the `.ms`
             * graphs and its G2P dictionaries). null = built-in ONNX voice from
             * APK assets. A non-null value selects [CardVoice] for the vocoder
             * (`mel2wav.ms`); the text2dur encoder is MindSpore Lite too, except
             * for the one HK416 graph that Lite cannot load (see [CardVoice.open]).
             */
            voiceDir: java.io.File? = null,
        ): TtsEngine {
            val meta = if (voiceDir == null) {
                VitsMeta.load(context.assets)
            } else {
                VitsMeta.fromJson(java.io.File(voiceDir, "meta.json").readText())
            }
            if (meta.pipeline != Pipeline.TWO_STAGE) {
                throw TtsSetupException(
                    "card '${meta.name}' declares pipeline ${meta.pipeline}; this engine only " +
                        "implements the two-stage text2dur -> mel2wav chain (SPEC section 0.1)"
                )
            }
            if (meta.sampleRate != TtsConfig.SAMPLE_RATE || meta.hopLength != TtsConfig.HOP_LENGTH) {
                throw TtsSetupException(
                    "card '${meta.name}' sample_rate=${meta.sampleRate} hop_length=${meta.hopLength}; " +
                        "this build is pinned to ${TtsConfig.SAMPLE_RATE}/${TtsConfig.HOP_LENGTH}"
                )
            }
            if (meta.symbols.size < 2) {
                throw TtsSetupException("card '${meta.name}' has an empty symbol table")
            }

            val effective = if (runtime.symbolCount != meta.symbols.size) {
                Log.w(
                    TtsConfig.TAG,
                    "runtime symbolCount=${runtime.symbolCount} replaced by meta.symbols=${meta.symbols.size}"
                )
                runtime.copy(symbolCount = meta.symbols.size)
            } else {
                runtime
            }

            val g2p = G2P(meta.symbols, meta.addBlank)
            if (voiceDir == null) {
                g2p.load(context.assets, meta)
            } else {
                g2p.loadCard(voiceDir, meta) { path ->
                    runCatching { Assets.readText(context.assets, path) }.getOrNull()
                }
                Log.i(TtsConfig.TAG, "G2P loaded(card)=${g2p.loaded} issues=${g2p.loadIssues}")
            }
            val onnx = OnnxTts(context, effective, encoderOnly = voiceDir != null)
            val audio = audioOut ?: AudioOut(context)
            return TtsEngine(
                context, meta, effective, g2p, onnx,
                voiceDir?.let { CardVoice(it, meta, onnx) },
                audio,
            )
        }

        // Short-input heuristic: probe\run_tts.py mirrors VitsEngine.ets and gives
        // every token round(3*length_scale) frames when the model predicts < 16.
        // That path produces about 0.1 s of noise for input like "   ". The
        // product rule (SPEC section 6.7) is to refuse such input before inference
        // and TtsEngine.isSpeakable() already does; this branch only remains for
        // numeric parity and is logged loudly when it fires.
        private fun shortInputFramesPerToken(lengthScale: Float): Int =
            (3.0f * lengthScale).roundToInt().coerceAtLeast(1)
    }

    /** Loads both OrtSessions. Blocking; call off the main thread. */
    fun warmUp() {
        runSerially {
            card?.open() ?: onnx.open()
            true
        }
    }

    /** Synthesis + playback. Returns the PCM; returns when playback has finished. */
    fun say(text: String): FloatArray = runSerially {
        val result = synthesizeNow(text)
        if (result.pcm.isEmpty()) {
            Log.i(TtsConfig.TAG, "say produced no audio: '${text.take(24)}' (${result.note})")
            return@runSerially result.pcm
        }
        val playMs = audio.playBlocking(result.pcm)
        Log.i(
            TtsConfig.TAG,
            "say ok: T=${result.tokens} Y=${result.frames} ${result.durationSeconds} s " +
                "total=${result.timing.totalMs} ms play=${playMs} ms"
        )
        result.pcm
    }

    /**
     * Splits into sentences, synthesises each, inserts GAP_MS of silence and plays
     * the concatenation once. This is what a streaming caller should use; in the
     * lower layers, or use the ids directly.
     *
     * TODO(streaming): this is not yet wired to the chat/LLM layer, and it does
     * not pre-synthesise the next sentence while the current one plays.
     */
    fun saySentences(text: String): FloatArray = runSerially {
        val parts = TtsText.split(text)
        if (parts.isEmpty()) {
            Log.i(TtsConfig.TAG, "saySentences: nothing to speak in '${text.take(24)}'")
            return@runSerially FloatArray(0)
        }
        val pieces = ArrayList<FloatArray>(parts.size)
        var total = 0
        for (part in parts) {
            val result = synthesizeNow(part)
            if (result.pcm.isEmpty()) {
                Log.w(TtsConfig.TAG, "sentence skipped (${result.note}): '${part.take(24)}'")
                continue
            }
            pieces.add(result.pcm)
            total += result.pcm.size
        }
        if (pieces.isEmpty()) return@runSerially FloatArray(0)
        val gapSamples = TtsConfig.SAMPLE_RATE * TtsConfig.GAP_MS / 1000
        val joined = FloatArray(total + gapSamples * (pieces.size - 1))
        var offset = 0
        for (index in pieces.indices) {
            pieces[index].copyInto(joined, offset)
            offset += pieces[index].size
            if (index != pieces.lastIndex) offset += gapSamples
        }
        val playMs = audio.playBlocking(joined)
        Log.i(
            TtsConfig.TAG,
            "saySentences: ${parts.size} sentence(s), ${pieces.size} synthesised, " +
                "${joined.size} samples (${(joined.size.toDouble() / TtsConfig.SAMPLE_RATE)} s), " +
                "play=${playMs} ms"
        )
        joined
    }

    /** Synthesis only, no playback. Serialised against say()/warmUp(). */
    fun synthesize(text: String): SynthesisResult = runSerially { synthesizeNow(text) }

    /** Debug entry point: push precomputed ids (no G2P) through the model. */
    fun synthesizeIds(ids: IntArray): SynthesisResult = runSerially {
        synthesizeIdsNow(ids, text = "<ids>")
    }

    /** Plays PCM produced elsewhere. Serialised; returns elapsed playback ms. */
    fun play(pcm: FloatArray): Long = runSerially {
        if (pcm.isEmpty()) 0L else audio.playBlocking(pcm)
    }

    fun sampleRate(): Int = TtsConfig.SAMPLE_RATE

    fun meta(): VitsMeta = meta

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val cleanup = worker.submit(Callable {
            try {
                card?.close()
                onnx.close()
            } catch (e: Exception) {
                Log.w(TtsConfig.TAG, "closing OnnxTts failed: ${e.message}")
            }
            try {
                audio.close()
            } catch (e: Exception) {
                Log.w(TtsConfig.TAG, "closing AudioOut failed: ${e.message}")
            }
            true
        })
        try {
            cleanup.get(3, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TtsConfig.TAG, "TTS cleanup did not finish: ${e.message}")
        }
        worker.shutdown()
        try {
            if (!worker.awaitTermination(2, TimeUnit.SECONDS)) worker.shutdownNow()
        } catch (e: InterruptedException) {
            worker.shutdownNow()
            Thread.currentThread().interrupt()
        }
        Log.i(TtsConfig.TAG, "TtsEngine closed")
    }

    // ------------------------------------------------------------- internals

    private fun synthesizeNow(text: String): SynthesisResult {
        val normalized = TtsText.normalize(text)
        if (normalized.isEmpty()) {
            return SynthesisResult.empty(text, normalized, "empty after normalization")
        }
        val start = SystemClock.elapsedRealtime()
        val g2pStart = start
        val card = com.livetts.android.core.CardStore.active(context)
        val cardKey = card?.let { "${it.dir.absolutePath}:${java.io.File(it.dir, "manifest.json").lastModified()}" }
        if (cardKey != g2pCardKey) {
            val accent = card?.let { c ->
                val voiceRoot = java.io.File(c.dir, c.voiceDir ?: "vits")
                val metaFile = java.io.File(voiceRoot, "meta.json")
                val path = runCatching { org.json.JSONObject(metaFile.readText()).optString("accent_dict") }.getOrNull()
                val candidate = java.io.File(voiceRoot, path?.takeIf { it.isNotBlank() } ?: "tts/accent_dict.json")
                if (candidate.canonicalPath.startsWith(c.dir.canonicalPath + java.io.File.separator))
                    runCatching { candidate.readText() }.getOrNull() else null
            }
            g2p.configureCard(card?.language ?: "ja", accent)
            g2pCardKey = cardKey
        }
        val parsed = g2p.textToIds(normalized)
        val g2pMs = SystemClock.elapsedRealtime() - g2pStart
        if (parsed.ids.isEmpty()) {
            Log.w(TtsConfig.TAG, "G2P text-only: language=${g2p.language} missing=${parsed.missingSymbols} unknown=${g2p.unknownChars} reason=${parsed.reason}")
            return SynthesisResult.empty(text, normalized, "G2P produced no symbol ids (phonemes='${parsed.phonemes}')")
        }
        if (!g2p.isSpeakable(parsed.ids)) {
            return SynthesisResult.empty(
                text, normalized,
                "only blanks/spaces after G2P (phonemes='${parsed.phonemes}', T=${parsed.ids.size})"
            )
        }
        return synthesizeIdsNow(parsed.ids, text, normalized, parsed.phonemes, g2pMs, start)
    }

    private fun synthesizeIdsNow(ids: IntArray, text: String): SynthesisResult {
        val start = SystemClock.elapsedRealtime()
        return synthesizeIdsNow(ids, text, text, "", 0L, start)
    }

    private fun synthesizeIdsNow(
        ids: IntArray,
        text: String,
        normalized: String,
        phonemes: String,
        g2pMs: Long,
        start: Long,
    ): SynthesisResult {
        if (ids.isEmpty()) {
            return SynthesisResult.empty(text, normalized, "empty id sequence")
        }
        if (!g2p.isSpeakable(ids)) {
            return SynthesisResult.empty(text, normalized, "no speakable tokens")
        }

        val text2DurStart = SystemClock.elapsedRealtime()
        val encoded = card?.encode(ids, config.sid) ?: onnx.text2Dur(ids, config.sid)
        val text2DurMs = SystemClock.elapsedRealtime() - text2DurStart

        val alignStart = SystemClock.elapsedRealtime()
        val wCeil = VitsAlign.wCeil(encoded.logw, encoded.xMask, encoded.tokens, config.lengthScale)
        var frames = 0
        for (value in wCeil) frames += value
        var usedFallback = false
        if (frames < TtsConfig.SHORT_INPUT_FRAMES) {
            if (!config.enableShortInputFallback) {
                throw TtsSynthesisException(
                    "model predicted only $frames frames (< ${TtsConfig.SHORT_INPUT_FRAMES}); " +
                        "refusing to synthesise noise-like output (SPEC section 6.7)"
                )
            }
            val perToken = shortInputFramesPerToken(config.lengthScale)
            wCeil.fill(perToken)
            frames = perToken * encoded.tokens
            usedFallback = true
            Log.w(
                TtsConfig.TAG,
                "short-input fallback engaged: T=${encoded.tokens} model_frames<" +
                    "${TtsConfig.SHORT_INPUT_FRAMES}, using $perToken frames/token -> Y=$frames"
            )
        }

        require(frames in 1..4096) { "Invalid audio length" }
        val gauss = if (config.noiseScale == 0.0f) null else VitsAlign.Gauss(config.gaussSeed)
        val zP = VitsAlign.expandAndNoise(
            encoded.mP, encoded.logsP, wCeil, encoded.tokens, frames, config.noiseScale, gauss
        )
        val alignMs = SystemClock.elapsedRealtime() - alignStart

        val melStart = SystemClock.elapsedRealtime()
        val pcm = card?.decode(zP, frames, config.sid) ?: onnx.mel2Wav(zP, frames, config.sid)
        val mel2WavMs = SystemClock.elapsedRealtime() - melStart
        if (pcm.size.toLong() != VitsAlign.samplesFor(frames)) {
            throw TtsSynthesisException(
                "model returned ${pcm.size} samples, expected Y*${TtsConfig.HOP_LENGTH}=${VitsAlign.samplesFor(frames)}"
            )
        }

        val totalMs = SystemClock.elapsedRealtime() - start
        Log.i(
            TtsConfig.TAG,
            "synth: ids=${ids.size} T=${encoded.tokens} Y=$frames samples=${pcm.size} " +
                "g2p=${g2pMs}ms t2d=${text2DurMs}ms align=${alignMs}ms m2w=${mel2WavMs}ms " +
                "total=${totalMs}ms"
        )
        return SynthesisResult(
            text = text,
            normalized = normalized,
            phonemes = phonemes,
            ids = ids,
            tokens = encoded.tokens,
            frames = frames,
            pcm = pcm,
            timing = SynthesisTiming(g2pMs, text2DurMs, alignMs, mel2WavMs, totalMs),
            note = if (usedFallback) "short-input fallback" else "",
            usedShortInputFallback = usedFallback,
        )
    }

    private fun <T> runSerially(block: () -> T): T {
        if (closed.get()) throw TtsSetupException("TtsEngine is closed")
        val future: Future<T> = worker.submit(Callable { block() })
        return try {
            future.get()
        } catch (e: ExecutionException) {
            when (val cause = e.cause) {
                is TtsSetupException -> throw cause
                is TtsSynthesisException -> throw cause
                is RuntimeException -> throw cause
                null -> throw TtsSynthesisException("TTS worker failed without a cause", e)
                else -> throw TtsSynthesisException(
                    "TTS worker failed: ${cause.javaClass.simpleName}: ${cause.message}", cause
                )
            }
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw TtsSynthesisException("interrupted while waiting for the TTS worker", e)
        }
    }
}
