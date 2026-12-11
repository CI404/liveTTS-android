package com.livetts.android.tts

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs

/**
 * On-device acceptance checks for the staged TTS implementation.
 *
 * Three independent entry points:
 *
 *  - [runOnnxOnly] needs ONLY the two ONNX assets. It reproduces the PC probe's
 *    reference input from ids, checks the encoder output against the values
 *    recorded by `probe\run_tts.py` (ORT 1.32.0, noise_scale=0), then runs the
 *    vocoder and checks the sample count and loudness. No G2P, no dictionaries,
 *    no audio output. This is the first thing to run after integration: session
 *    creation is where a missing ONNX kernel throws, and the numeric checks catch
 *    a wrong tensor layout or a wrong x_lengths.
 *
 *  - [runG2p] needs meta.json + the two dictionary assets. It compares the Kotlin
 *    G2P against 6 curated vectors from the Python reference port, plus the full
 *    67-id sequence for the default sentence and the "spaces only" guard.
 *
 *  - [runEndToEndNoAudio] additionally exercises the whole TtsEngine path with
 *    noise_scale=0 and checks the deterministic PCM statistics. Still no playback.
 *
 * Reference input: <assets-dir>\vits\onnx\v2\v2_io.npz `x`, 67 ids for the
 * 33 phonemes "ʃI↑ki↓kaN, jɯ↓Nbiga de↑kima↓ʃIta." (T=67, Y=212, 54272 samples).
 * NOTE that this vector contains two space tokens (id 51) because it was produced
 * by pyopenjtalk for the exporter, not by G2P.ets. It is used here precisely
 * because it is independent of our frontend; [REFERENCE_G2P_IDS] is the id
 * sequence our own G2P must produce for the default run_tts sentence.
 */
object TtsSelfTest {

    data class Step(val name: String, val ok: Boolean, val detail: String) {
        override fun toString(): String = (if (ok) "OK   " else "FAIL ") + name + "  " + detail
    }

    // ids from <assets-dir>\vits\onnx\v2\v2_io.npz `x` (the exporter's own input).
    private val REFERENCE_IDS = intArrayOf(
        0, 38, 0, 10, 0, 50, 0, 24, 0, 22, 0, 49, 0, 24, 0, 15, 0, 11, 0, 1, 0, 51,
        0, 23, 0, 41, 0, 49, 0, 11, 0, 16, 0, 22, 0, 20, 0, 15, 0, 51, 0, 17, 0, 18,
        0, 50, 0, 24, 0, 22, 0, 26, 0, 15, 0, 49, 0, 38, 0, 10, 0, 32, 0, 15, 0, 2, 0,
    )

    /** probe\run_tts.py default sentence; ids verified against probe\g2p.py (33 phonemes). */
    private const val REFERENCE_G2P_TEXT = "おはよう、今日も一緒に頑張ろうね"
    private val REFERENCE_G2P_IDS = intArrayOf(
        0, 28, 0, 50, 0, 21, 0, 15, 0, 36, 0, 28, 0, 28, 0, 1, 0, 24, 0, 36, 0, 28,
        0, 49, 0, 28, 0, 26, 0, 28, 0, 22, 0, 50, 0, 13, 0, 38, 0, 28, 0, 27, 0, 22,
        0, 20, 0, 15, 0, 50, 0, 11, 0, 16, 0, 15, 0, 30, 0, 28, 0, 28, 0, 27, 0, 18, 0,
    )

    // End-to-end (G2P -> text2dur -> align -> mel2wav) with noise_scale=0, ORT 1.32.0 PC.
    private const val E2E_FRAMES = 239
    private const val E2E_SAMPLES = 61184
    private const val E2E_PEAK = 0.733715355
    private const val E2E_RMS = 0.183674778
    private const val E2E_TOLERANCE_PEAK = 0.02
    private const val E2E_TOLERANCE_RMS = 0.003

    private const val REFERENCE_TOKENS = 67
    private const val REFERENCE_FRAMES = 212
    private const val REFERENCE_SAMPLES = 54272
    private const val REFERENCE_LOGW_MEAN = 0.608372390
    private const val REFERENCE_ZP_FIRST = 0.04723
    private const val REFERENCE_PEAK = 0.760415375
    private const val REFERENCE_RMS = 0.156838250

    private const val LOGW_MEAN_TOLERANCE = 2e-3
    private const val ZP_FIRST_TOLERANCE = 1e-4
    private const val PEAK_TOLERANCE = 0.02
    private const val RMS_TOLERANCE = 0.003

    /** Session creation + text2dur + mel2wav. No dictionaries, no playback. */
    fun runOnnxOnly(
        context: Context,
        config: TtsRuntimeConfig = TtsRuntimeConfig(noiseScale = 0.0f),
    ): List<Step> {
        val steps = ArrayList<Step>(8)
        val onnx = OnnxTts(context, config)
        try {
            val openStart = SystemClock.elapsedRealtime()
            try {
                onnx.open()
            } catch (e: Exception) {
                steps.add(Step("onnx.open (operator coverage gate)", false, describe(e)))
                return steps
            }
            steps.add(
                Step(
                    "onnx.open (operator coverage gate)",
                    true,
                    "both sessions created in ${SystemClock.elapsedRealtime() - openStart} ms; " +
                        "a missing kernel would have thrown here"
                )
            )

            val encoded = try {
                onnx.text2Dur(REFERENCE_IDS)
            } catch (e: Exception) {
                steps.add(Step("text2dur", false, describe(e)))
                return steps
            }
            steps.add(Step("text2dur tokens", encoded.tokens == REFERENCE_TOKENS,
                "tokens=${encoded.tokens} expected=$REFERENCE_TOKENS"))
            steps.add(Step("text2dur sizes",
                encoded.mP.size == TtsConfig.HIDDEN_DIM * REFERENCE_TOKENS &&
                    encoded.logsP.size == TtsConfig.HIDDEN_DIM * REFERENCE_TOKENS &&
                    encoded.xMask.size == REFERENCE_TOKENS &&
                    encoded.logw.size == REFERENCE_TOKENS,
                "m_p=${encoded.mP.size} logs_p=${encoded.logsP.size} " +
                    "x_mask=${encoded.xMask.size} logw=${encoded.logw.size}"))

            val logwMean = mean(encoded.logw)
            steps.add(Step("text2dur logw mean",
                abs(logwMean - REFERENCE_LOGW_MEAN) <= LOGW_MEAN_TOLERANCE,
                "got=${format(logwMean)} expected=${format(REFERENCE_LOGW_MEAN)} " +
                    "tol=$LOGW_MEAN_TOLERANCE (catches a wrong x_lengths / wrong batch dim)"))
            steps.add(Step("text2dur x_mask all ones",
                minValue(encoded.xMask) > 0.999 && maxValue(encoded.xMask) < 1.001,
                "range=[${format(minValue(encoded.xMask))},${format(maxValue(encoded.xMask))}]"))

            val wCeil = VitsAlign.wCeil(encoded.logw, encoded.xMask, encoded.tokens, config.lengthScale)
            var frames = 0
            for (value in wCeil) frames += value
            steps.add(Step("duration frames", frames == REFERENCE_FRAMES,
                "sum(w_ceil)=$frames expected=$REFERENCE_FRAMES"))

            val gauss = if (config.noiseScale == 0.0f) null else VitsAlign.Gauss(config.gaussSeed)
            val zP = try {
                VitsAlign.expandAndNoise(
                    encoded.mP, encoded.logsP, wCeil, encoded.tokens, frames,
                    config.noiseScale, gauss
                )
            } catch (e: Exception) {
                steps.add(Step("align expand", false, describe(e)))
                return steps
            }
            steps.add(Step("align z_p size",
                zP.size == TtsConfig.HIDDEN_DIM * frames,
                "size=${zP.size} expected=${TtsConfig.HIDDEN_DIM * frames}"))
            steps.add(Step("align z_p[0]",
                abs(zP[0].toDouble() - REFERENCE_ZP_FIRST) <= ZP_FIRST_TOLERANCE,
                "got=${format(zP[0].toDouble())} expected=${format(REFERENCE_ZP_FIRST)} " +
                    "(catches time-major vs channel-major layout)"))

            val pcm = try {
                onnx.mel2Wav(zP, frames)
            } catch (e: Exception) {
                steps.add(Step("mel2wav", false, describe(e)))
                return steps
            }
            steps.add(Step("mel2wav samples", pcm.size == REFERENCE_SAMPLES,
                "${pcm.size} samples expected=$REFERENCE_SAMPLES " +
                    "(Y*${TtsConfig.HOP_LENGTH}=${frames * TtsConfig.HOP_LENGTH})"))
            steps.add(Step("mel2wav peak",
                abs(peak(pcm) - REFERENCE_PEAK) <= PEAK_TOLERANCE,
                "got=${format(peak(pcm))} expected=${format(REFERENCE_PEAK)}"))
            steps.add(Step("mel2wav rms",
                abs(rms(pcm) - REFERENCE_RMS) <= RMS_TOLERANCE,
                "got=${format(rms(pcm))} expected=${format(REFERENCE_RMS)} " +
                    "(${format(pcm.size.toDouble() / TtsConfig.SAMPLE_RATE)} s at " +
                    "${TtsConfig.SAMPLE_RATE} Hz)"))
            return steps
        } finally {
            try {
                onnx.close()
            } catch (e: Exception) {
                Log.w(TtsConfig.TAG, "self-test close failed: ${e.message}")
            }
        }
    }

    /**
     * G2P-only checks against the expected output of probe\g2p.py on this card.
     * Requires meta.json + accent_dict.json + kana_phoneme.json in assets.
     */
    fun runG2p(context: Context): List<Step> {
        val steps = ArrayList<Step>(8)
        val meta = try {
            VitsMeta.load(context.assets)
        } catch (e: Exception) {
            steps.add(Step("meta.json", false, describe(e)))
            return steps
        }
        val g2p = G2P(meta.symbols, meta.addBlank)
        try {
            g2p.load(context.assets, meta)
        } catch (e: Exception) {
            steps.add(Step("dictionaries", false, describe(e)))
            return steps
        }

        val cases = listOf(
            Triple("おはよう", "o\u2191hayoo", 15),
            Triple("ガンダム", "gaNdam\u026F", 15),
            Triple("「こんにちは」", "ko\u2191Nni\u02A7iwa", 21),
            Triple("123 456", " ", 3),
            Triple("\u30FC\u30FC\u30FC", "", 0),
            Triple("あ\u301Cい", "ai", 5),
        )
        for ((text, phonemes, idCount) in cases) {
            val result = g2p.textToIds(TtsText.normalize(text))
            steps.add(
                Step(
                    "g2p '$text'",
                    result.phonemes == phonemes && result.ids.size == idCount,
                    "phonemes='${result.phonemes}' ids=${result.ids.size} " +
                        "(expected '$phonemes' / $idCount)"
                )
            )
        }

        // Default run_tts sentence: G2P must produce exactly the ids verified on PC.
        val result = g2p.textToIds(TtsText.normalize(REFERENCE_G2P_TEXT))
        steps.add(
            Step(
                "g2p default sentence ids",
                result.ids.contentEquals(REFERENCE_G2P_IDS),
                "T=${result.ids.size} expected=${REFERENCE_G2P_IDS.size}, " +
                    "phonemes='${result.phonemes}'"
            )
        )
        steps.add(
            Step(
                "g2p speakable guard",
                !g2p.isSpeakable(g2p.textToIds(TtsText.normalize("   ")).ids) &&
                    g2p.isSpeakable(result.ids),
                "three spaces must be rejected; the reference sentence must pass"
            )
        )
        return steps
    }

    /**
     * End-to-end without playback: real meta.json, real dictionaries, real G2P,
     * both sessions, noise_scale=0. Requires all five assets.
     * Numbers are the PC run of the same algorithm against the same models.
     */
    fun runEndToEndNoAudio(context: Context): List<Step> {
        val steps = ArrayList<Step>(8)
        val config = TtsRuntimeConfig(noiseScale = 0.0f)
        val engine = try {
            TtsEngine.create(context, config)
        } catch (e: Exception) {
            steps.add(Step("engine create (meta.json + dictionaries)", false, describe(e)))
            return steps
        }
        try {
            val warmStart = SystemClock.elapsedRealtime()
            try {
                engine.warmUp()
            } catch (e: Exception) {
                steps.add(Step("engine warmUp", false, describe(e)))
                return steps
            }
            steps.add(
                Step(
                    "engine warmUp",
                    true,
                    "sessions ready in ${SystemClock.elapsedRealtime() - warmStart} ms"
                )
            )

            val result = try {
                engine.synthesize(REFERENCE_G2P_TEXT)
            } catch (e: Exception) {
                steps.add(Step("synthesize", false, describe(e)))
                return steps
            }
            steps.add(Step("e2e ids", result.ids.contentEquals(REFERENCE_G2P_IDS),
                "T=${result.tokens} expected=${REFERENCE_G2P_IDS.size}"))
            steps.add(Step("e2e frames", result.frames == E2E_FRAMES,
                "Y=${result.frames} expected=$E2E_FRAMES"))
            steps.add(Step("e2e samples", result.pcm.size == E2E_SAMPLES,
                "${result.pcm.size} expected=$E2E_SAMPLES (${format(result.durationSeconds)} s)"))
            steps.add(Step("e2e peak", abs(peak(result.pcm) - E2E_PEAK) <= E2E_TOLERANCE_PEAK,
                "got=${format(peak(result.pcm))} expected=${format(E2E_PEAK)}"))
            steps.add(Step("e2e rms", abs(rms(result.pcm) - E2E_RMS) <= E2E_TOLERANCE_RMS,
                "got=${format(rms(result.pcm))} expected=${format(E2E_RMS)}"))
            steps.add(Step("e2e short-input fallback not used", !result.usedShortInputFallback,
                "fallback=${result.usedShortInputFallback}"))
        } finally {
            try {
                engine.close()
            } catch (e: Exception) {
                Log.w(TtsConfig.TAG, "self-test engine close failed: ${e.message}")
            }
        }
        return steps
    }

    /** Runs all three checks, logs every step, returns true only if all passed. */
    fun runAllAndLog(context: Context): Boolean {
        val steps = ArrayList<Step>()
        steps.addAll(runOnnxOnly(context))
        steps.addAll(runG2p(context))
        steps.addAll(runEndToEndNoAudio(context))
        var allOk = true
        for (step in steps) {
            if (step.ok) Log.i(TtsConfig.TAG, "selftest $step") else Log.e(TtsConfig.TAG, "selftest $step")
            allOk = allOk && step.ok
        }
        Log.i(TtsConfig.TAG, "selftest ${if (allOk) "PASS" else "FAIL"} (${steps.size} checks)")
        return allOk
    }

    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message}"
}
