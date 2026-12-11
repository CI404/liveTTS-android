package com.livetts.android.tts

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * On-device acceptance run for the A7 integration of A2's TTS staging.
 *
 * This is deliberately thin glue around the staged code, not a second
 * implementation: every check below is one entry point of [TtsSelfTest], run in
 * the order prescribed by docs/tts/kotlin/INTEGRATION.md section 3:
 *
 *   1. runOnnxOnly()          operator coverage gate + numeric layout (needs only ONNX)
 *   2. runG2p()               meta.json + both dictionaries, G2P vectors
 *   3. runEndToEndNoAudio()   full engine, noise_scale=0, deterministic checks
 *   4. say(text)              real playback through AudioOut
 *
 * Two WAV files are written so the audio can be pulled off the device and
 * measured when the emulator runs with -no-audio:
 *
 *   files/tts-selftest.wav   noise_scale=0 synthesis (comparable with the PC
 *                            baseline: 61184 samples = 2.774785 s, peak 0.733715,
 *                            rms 0.183675)
 *   files/tts-say.wav        the PCM say() actually played (noise_scale=0.667,
 *                            the product default), so "what the speaker got" is
 *                            evidence too
 *
 * Every line is logged under [TtsConfig.TAG] ("LivettsTts") with the "selftest "
 * prefix, so `adb logcat -s LivettsTts` captures the whole run.
 */
object TtsDeviceSelfTest {

    /** Same sentence as TtsSelfTest's reference (probe\run_tts.py default). */
    const val REFERENCE_TEXT = "おはよう、今日も一緒に頑張ろうね"

    const val WAV_SELFTEST = "tts-selftest.wav"
    const val WAV_SAY = "tts-say.wav"

    private const val TAG = TtsConfig.TAG

    /**
     * Runs the four stages plus the WAV captures on the CALLING thread
     * ([TtsEngine.say] blocks until playback ends, so never call this on the
     * main thread). Returns true only if every check passed.
     */
    fun run(context: Context, onLine: (String) -> Unit = {}): Boolean {
        val app = context.applicationContext
        var allOk = true

        fun emit(line: String) {
            Log.i(TAG, "selftest $line")
            onLine(line)
        }

        fun reportSteps(title: String, steps: List<TtsSelfTest.Step>): Boolean {
            var ok = steps.isNotEmpty()
            for (step in steps) {
                if (step.ok) Log.i(TAG, "selftest $step") else Log.e(TAG, "selftest $step")
                onLine(step.toString())
                ok = ok && step.ok
            }
            emit("$title => " + if (ok) "PASS" else "FAIL")
            return ok
        }

        fun phase(title: String, body: () -> List<TtsSelfTest.Step>): Boolean {
            return try {
                reportSteps(title, body())
            } catch (e: Exception) {
                emit("$title threw ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }

        emit(
            "device ${Build.MANUFACTURER} ${Build.MODEL} / API ${Build.VERSION.SDK_INT} " +
                "/ abi ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"} / filesDir ${app.filesDir}"
        )
        val started = SystemClock.elapsedRealtime()

        // 1. Operator coverage gate: open() creates both OrtSessions; a missing
        //    kernel throws there. Also checks logw/frames/z_p/sample count.
        emit("-- 1/4 onnx-only (operator coverage + numeric layout)")
        allOk = phase("onnx-only") { TtsSelfTest.runOnnxOnly(app) } && allOk

        // 2. G2P against meta.json + accent_dict.json + kana_phoneme.json.
        emit("-- 2/4 g2p (meta.json + dictionaries)")
        allOk = phase("g2p") { TtsSelfTest.runG2p(app) } && allOk

        // 3. End to end, no playback, noise_scale=0: the deterministic numbers
        //    from the PC probe (Y=239, 61184 samples, peak 0.733715 / rms 0.183675).
        emit("-- 3/4 end-to-end, no audio (noise_scale=0)")
        allOk = phase("e2e") { TtsSelfTest.runEndToEndNoAudio(app) } && allOk

        // 3b. Same deterministic synthesis, kept on disk as WAV. TtsSelfTest only
        //     returns step results, so the PCM is produced once more here; the
        //     sessions are created again (the 115 MB asset copy happens once).
        emit("-- 3b/4 wav capture (noise_scale=0, baseline comparable)")
        allOk = captureWav(app, noiseScale = 0.0f, fileName = WAV_SELFTEST, emit = ::emit) && allOk

        // 4. Real playback through AudioTrack. Returns the PCM after it finishes,
        //    so the file below is exactly what the speaker received.
        emit("-- 4/4 say (AudioTrack playback, default noise_scale)")
        allOk = phaseSay(app, ::emit) && allOk

        val elapsed = SystemClock.elapsedRealtime() - started
        emit("result ${if (allOk) "PASS" else "FAIL"} in ${elapsed} ms")
        return allOk
    }

    /** Stage 4: default config (noise_scale=0.667), say() blocks until playback ends. */
    private fun phaseSay(app: Context, emit: (String) -> Unit): Boolean {
        val engine = try {
            TtsEngine.create(app)
        } catch (e: Exception) {
            emit("say engine create FAILED: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        try {
            engine.warmUp()
            val pcm = engine.say(REFERENCE_TEXT)
            if (pcm.isEmpty()) {
                emit("FAIL say produced no PCM")
                return false
            }
            val file = writeWav(File(app.filesDir, WAV_SAY), pcm)
            emit(
                "say wav ${file.absolutePath} ${file.length()} B: ${describePcm(pcm)}"
            )
            return true
        } catch (e: Exception) {
            emit("say FAILED: ${e.javaClass.simpleName}: ${e.message}")
            return false
        } finally {
            try {
                engine.close()
            } catch (e: Exception) {
                Log.w(TAG, "selftest say engine close failed: ${e.message}")
            }
        }
    }

    /** Synthesise with a fixed noise_scale and keep the PCM as WAV (no playback). */
    private fun captureWav(
        app: Context,
        noiseScale: Float,
        fileName: String,
        emit: (String) -> Unit,
    ): Boolean {
        val engine = try {
            TtsEngine.create(app, TtsRuntimeConfig(noiseScale = noiseScale))
        } catch (e: Exception) {
            emit("wav engine create FAILED: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        try {
            engine.warmUp()
            val result = engine.synthesize(REFERENCE_TEXT)
            if (result.pcm.isEmpty()) {
                emit("FAIL synthesize produced no PCM (${result.note})")
                return false
            }
            val file = writeWav(File(app.filesDir, fileName), result.pcm)
            emit(
                "wav ${file.absolutePath} ${file.length()} B: Y=${result.frames} " +
                    "T=${result.tokens} ${describePcm(result.pcm)}"
            )
            return true
        } catch (e: Exception) {
            emit("wav synthesis FAILED: ${e.javaClass.simpleName}: ${e.message}")
            return false
        } finally {
            try {
                engine.close()
            } catch (e: Exception) {
                Log.w(TAG, "selftest wav engine close failed: ${e.message}")
            }
        }
    }

    // -------------------------------------------------------------------- WAV

    /**
     * Writes mono 16-bit PCM WAV. The float -> int16 conversion reuses
     * [AudioOut.toPcm16] so the file is bit-identical to what AudioTrack plays
     * (clip to [-1,1], round half to even, scale 32767).
     */
    private fun writeWav(file: File, pcm: FloatArray): File {
        val pcm16 = AudioOut().toPcm16(pcm)
        val dataBytes = pcm16.size * 2
        FileOutputStream(file).use { output ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + dataBytes)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)                        // fmt chunk size
            header.putShort(1)                       // PCM
            header.putShort(1)                       // mono
            header.putInt(TtsConfig.SAMPLE_RATE)
            header.putInt(TtsConfig.SAMPLE_RATE * 2) // byte rate
            header.putShort(2)                       // block align
            header.putShort(16)                      // bits per sample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataBytes)
            output.write(header.array())

            val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in pcm16) body.putShort(sample)
            output.write(body.array())
        }
        return file
    }

    private fun describePcm(pcm: FloatArray): String =
        "${pcm.size} samples / ${format(pcm.size.toDouble() / TtsConfig.SAMPLE_RATE)} s @ " +
            "${TtsConfig.SAMPLE_RATE} Hz, peak=${format(peak(pcm))} rms=${format(rms(pcm))}"
}
