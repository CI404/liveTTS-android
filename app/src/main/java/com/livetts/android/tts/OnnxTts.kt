package com.livetts.android.tts

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * ONNX Runtime wrapper for the two-stage HK416 pipeline.
 *
 * Contract, verified bit-exact on PC against the exporter's v2_io.npz
 * (`probe\validate_ref.py`: 7 tensors, max_abs_err = 0.0):
 *
 *   text2dur: x[1,T] int64, x_lengths[1] int64, sid[1] int64
 *             -> m_p[1,192,T], logs_p[1,192,T], x_mask[1,1,T], logw[1,1,T]  (all float32)
 *   mel2wav : z_p[1,192,Y] float32, y_mask[1,1,Y]=1.0, sid[1] int64
 *             -> audio[1,1,Y*256] float32
 *
 * Everything is float32. There is no fp16 ONNX in this project; the
 * `preferred_fp16` switch in the HarmonyOS code was a MindSpore runtime option
 * (SPEC section 0.4). Passing a float16 tensor here fails at run() with
 * "Unexpected input data type. Actual: (tensor(float16)) , expected: (tensor(float))".
 *
 * Sessions are created once and reused; creating an OrtSession parses 26.9 MB /
 * 88.4 MB of graph and costs hundreds of milliseconds (PC: 266-358 ms + 111-187 ms).
 *
 * The two host-side stages that are NOT in the ONNX graph (SPEC section 5) live
 * in [VitsAlign] at the bottom of this file, next to the IO they consume.
 */
class OnnxTts(
    private val context: Context,
    private val config: TtsRuntimeConfig = TtsRuntimeConfig(),
    /**
     * Card voice mode: only the text2dur encoder session is materialised/opened,
     * because the card's MindSpore Lite decoder (`mel2wav.ms`) replaces the ONNX
     * vocoder. Used by [CardVoice] for the one HK416 encoder export that the Lite
     * runtime cannot load (see CardVoice.open).
     */
    private val encoderOnly: Boolean = false,
) : AutoCloseable {

    private val lock = Any()

    private var environment: OrtEnvironment? = null
    private var text2DurSession: OrtSession? = null
    private var mel2WavSession: OrtSession? = null
    private var opened: Boolean = false
    private var closed: Boolean = false
    // All public methods are @Synchronized on `this`; there is intentionally no
    // second lock, so open()/close()/run() can never interleave on one instance.

    // ------------------------------------------------------------------ open

    /**
     * Creates the environment and both sessions. Safe to call repeatedly.
     * Throws [TtsSetupException] when the model files are absent/corrupt and
     * [TtsSynthesisException] when ORT cannot load or run the graph (this is the
     * operator-coverage gate: ORT resolves kernels during session creation).
     */
    @Synchronized
    fun open() {
        if (closed) throw TtsSetupException("OnnxTts is closed")
        if (opened) return

        val env = try {
            OrtEnvironment.getEnvironment(
                OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING,
                TtsConfig.TAG
            )
        } catch (e: OrtException) {
            throw TtsSetupException("cannot create OrtEnvironment: ${e.message}", e)
        }
        environment = env
        Log.i(TtsConfig.TAG, "ONNX Runtime ${env.version}")

        // ORT's official Android build contains 1DS telemetry, on by default
        // (docs/Privacy.md). The APK also gets the AAR's TelemetryInitializer
        // provider, see GRADLE_SNIPPET.md section 4. Turn it off explicitly.
        try {
            env.setTelemetry(false)
        } catch (e: Exception) {
            Log.w(TtsConfig.TAG, "OrtEnvironment.setTelemetry(false) failed: ${e.message}")
        }

        val text2DurFile = materialize(
            config.text2DurAsset, TtsConfig.TEXT2DUR_BYTES, TtsConfig.TEXT2DUR_SHA256
        )
        val mel2WavFile = if (encoderOnly) null else materialize(
            config.mel2WavAsset, TtsConfig.MEL2WAV_BYTES, TtsConfig.MEL2WAV_SHA256
        )

        try {
            text2DurSession = createSession(env, text2DurFile, TEXT2DUR_CONTRACT)
            if (mel2WavFile != null) mel2WavSession = createSession(env, mel2WavFile, MEL2WAV_CONTRACT)
        } catch (e: Exception) {
            // Do not leave half a pipeline behind: the caller may retry open().
            closeSessionsQuietly()
            throw e
        }
        opened = true
        Log.i(TtsConfig.TAG, "TTS sessions ready")
    }

    private fun closeSessionsQuietly() {
        try {
            text2DurSession?.close()
        } catch (e: Exception) {
            Log.w(TtsConfig.TAG, "closing text2dur session failed: ${e.message}")
        }
        try {
            mel2WavSession?.close()
        } catch (e: Exception) {
            Log.w(TtsConfig.TAG, "closing mel2wav session failed: ${e.message}")
        }
        text2DurSession = null
        mel2WavSession = null
    }

    private fun createSession(env: OrtEnvironment, file: File, contract: IoContract): OrtSession {
        val options = OrtSession.SessionOptions()
        val start = SystemClock.elapsedRealtime()
        try {
            options.setIntraOpNumThreads(config.intraOpThreads)
            options.setInterOpNumThreads(config.interOpThreads)
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
        } catch (e: OrtException) {
            options.close()
            throw TtsSetupException("cannot configure SessionOptions: ${e.message}", e)
        }

        val session = try {
            env.createSession(file.absolutePath, options)
        } catch (e: OrtException) {
            throw TtsSynthesisException(
                "OrtSession creation failed for ${file.name} (${file.length()} B). " +
                    "A missing kernel shows up here as 'No Op registered for ...' / " +
                    "'Could not find an implementation for ...'. Raw error: ${e.message}",
                e
            )
        } finally {
            options.close()
        }

        val elapsed = SystemClock.elapsedRealtime() - start
        Log.i(TtsConfig.TAG, "session ${file.name} (${file.length() / 1024 / 1024} MB) in $elapsed ms")
        try {
            contract.validate(session)
        } catch (e: Exception) {
            session.close()
            throw e
        }
        return session
    }

    // -------------------------------------------------------------- text2dur

    /**
     * Runs the encoder plus duration predictor.
     *
     * [ids] is the final id sequence INCLUDING add_blank blanks, i.e. T = 2N+1.
     * `x_lengths` is derived from `ids.size` inside this method and can therefore
     * never disagree with `x`; that class of bug is silent in the model (filling
     * 1 or T/2 changes logw by up to 3.49 without raising), so the only safe
     * design is to not accept it from the caller at all.
     */
    @Synchronized
    fun text2Dur(ids: IntArray, sid: Int = config.sid): Encoded {
        ensureOpen()
        val env = environment ?: throw TtsSetupException("ORT environment is not initialised")
        val session = text2DurSession ?: throw TtsSetupException("text2dur session is not initialised")

        if (ids.isEmpty()) throw TtsSynthesisException("text2dur called with an empty id sequence")
        for (index in ids.indices) {
            if (ids[index] !in 0 until config.symbolCount) {
                throw TtsSynthesisException(
                    "id[${index}]=${ids[index]} is outside meta symbol table 0..${config.symbolCount - 1}"
                )
            }
        }
        if (sid != TtsConfig.DEFAULT_SID) {
            throw TtsSynthesisException("sid=$sid rejected: only sid=0 is enabled")
        }

        val tokens = ids.size
        val xLongs = LongArray(tokens) { ids[it].toLong() }
        val lengths = longArrayOf(tokens.toLong())
        val sidValue = longArrayOf(sid.toLong())
        Log.d(
            TtsConfig.TAG,
            "text2dur feed: x=[1,$tokens] x_lengths=[$tokens] sid=[$sid]"
        )

        val start = SystemClock.elapsedRealtime()
        val feed = HashMap<String, OnnxTensor>(4)
        try {
            feed["x"] = OnnxTensor.createTensor(
                env, LongBuffer.wrap(xLongs), longArrayOf(1, tokens.toLong())
            )
            feed["x_lengths"] = OnnxTensor.createTensor(
                env, LongBuffer.wrap(lengths), longArrayOf(1)
            )
            feed["sid"] = OnnxTensor.createTensor(
                env, LongBuffer.wrap(sidValue), longArrayOf(1)
            )
            val result = try {
                session.run(feed)
            } catch (e: OrtException) {
                throw TtsSynthesisException(
                    "text2dur run failed (T=$tokens, sid=$sid): ${e.message}", e
                )
            }
            try {
                val mP = readFloat(result, "m_p", longArrayOf(1, TtsConfig.HIDDEN_DIM.toLong(), tokens.toLong()))
                val logsP = readFloat(result, "logs_p", longArrayOf(1, TtsConfig.HIDDEN_DIM.toLong(), tokens.toLong()))
                val xMask = readFloat(result, "x_mask", longArrayOf(1, 1, tokens.toLong()))
                val logw = readFloat(result, "logw", longArrayOf(1, 1, tokens.toLong()))
                if (mP.size != TtsConfig.HIDDEN_DIM * tokens ||
                    logsP.size != TtsConfig.HIDDEN_DIM * tokens ||
                    xMask.size != tokens ||
                    logw.size != tokens
                ) {
                    throw TtsSynthesisException(
                        "text2dur output sizes disagree with T=$tokens: " +
                            "m_p=${mP.size} logs_p=${logsP.size} x_mask=${xMask.size} logw=${logw.size}"
                    )
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                Log.i(
                    TtsConfig.TAG,
                    "text2dur T=$tokens in $elapsed ms; logw mean=${format(mean(logw))} " +
                        "min=${format(minValue(logw))} max=${format(maxValue(logw))}; " +
                        "x_mask range=[${format(minValue(xMask))},${format(maxValue(xMask))}]"
                )
                return Encoded(tokens, mP, logsP, xMask, logw)
            } finally {
                result.close()
            }
        } finally {
            for (tensor in feed.values) {
                try {
                    tensor.close()
                } catch (ignored: Exception) {
                    // closing a tensor must not mask the original failure
                }
            }
        }
    }

    // ---------------------------------------------------------------- mel2wav

    /**
     * Runs the vocoder. [frames] is Y (number of mel frames); [zP] must be the
     * aligned channel-major [192,Y] block, and `y_mask` is built here as all 1.0
     * because passing zeros damages the output (measured max deviation 0.8256).
     *
     * The returned length is checked to be exactly `frames * 256`; a mismatch
     * means the caller passed a wrong Y, which is the one silent failure that
     * survives all shape checks inside the graph.
     */
    @Synchronized
    fun mel2Wav(zP: FloatArray, frames: Int, sid: Int = config.sid): FloatArray {
        ensureOpen()
        val env = environment ?: throw TtsSetupException("ORT environment is not initialised")
        val session = mel2WavSession ?: throw TtsSetupException("mel2wav session is not initialised")

        if (frames <= 0) throw TtsSynthesisException("mel2wav called with frames=$frames")
        val expectedZp = TtsConfig.HIDDEN_DIM.toLong() * frames.toLong()
        if (zP.size.toLong() != expectedZp) {
            throw TtsSynthesisException(
                "z_p has ${zP.size} floats, expected 192*$frames=$expectedZp; " +
                    "the frame count and the aligned tensor disagree"
            )
        }
        if (sid != TtsConfig.DEFAULT_SID) {
            throw TtsSynthesisException("sid=$sid rejected: only sid=0 is enabled")
        }

        val yMask = FloatArray(frames) { 1.0f }
        val sidValue = longArrayOf(sid.toLong())
        val expectedSamples = frames.toLong() * TtsConfig.HOP_LENGTH.toLong()
        Log.d(
            TtsConfig.TAG,
            "mel2wav feed: z_p=[1,192,$frames] y_mask=[1,1,$frames] (all 1.0) sid=[$sid]"
        )

        val start = SystemClock.elapsedRealtime()
        val feed = HashMap<String, OnnxTensor>(4)
        try {
            feed["z_p"] = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(zP), longArrayOf(1, TtsConfig.HIDDEN_DIM.toLong(), frames.toLong())
            )
            feed["y_mask"] = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(yMask), longArrayOf(1, 1, frames.toLong())
            )
            feed["sid"] = OnnxTensor.createTensor(
                env, LongBuffer.wrap(sidValue), longArrayOf(1)
            )
            val result = try {
                session.run(feed)
            } catch (e: OrtException) {
                throw TtsSynthesisException(
                    "mel2wav run failed (frames=$frames): ${e.message}", e
                )
            }
            try {
                val audio = readFloat(result, "audio", longArrayOf(1, 1, expectedSamples))
                if (audio.size.toLong() != expectedSamples) {
                    throw TtsSynthesisException(
                        "audio has ${audio.size} samples, expected $frames*256=$expectedSamples"
                    )
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                val seconds = audio.size.toDouble() / TtsConfig.SAMPLE_RATE
                Log.i(
                    TtsConfig.TAG,
                    "mel2wav Y=$frames -> ${audio.size} samples (${format(seconds)} s) in " +
                        "$elapsed ms; peak=${format(peak(audio))} rms=${format(rms(audio))}"
                )
                return audio
            } finally {
                result.close()
            }
        } finally {
            for (tensor in feed.values) {
                try {
                    tensor.close()
                } catch (ignored: Exception) {
                    // see text2Dur
                }
            }
        }
    }

    // ----------------------------------------------------------------- utils

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        closeSessionsQuietly()
        // The OrtEnvironment is process-wide and shared; do not close it here.
        opened = false
        Log.i(TtsConfig.TAG, "TTS sessions closed")
    }

    private fun ensureOpen() {
        if (!opened) open()
    }

    private fun materialize(assetPath: String, expectedBytes: Long, expectedSha256: String): File {
        val target = TtsConfig.modelFile(context.filesDir, assetPath)
        val parent = target.parentFile
            ?: throw TtsSetupException("cannot resolve model directory for $target")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw TtsSetupException("cannot create model directory $parent")
        }

        if (target.isFile && target.length() == expectedBytes) {
            if (!config.verifyModelSha256 || sha256(target) == expectedSha256) {
                return target
            }
            Log.w(TtsConfig.TAG, "${target.name} sha256 mismatch, copying the asset again")
        }

        val temp = File(parent, target.name + ".tmp")
        if (temp.exists() && !temp.delete()) {
            throw TtsSetupException("cannot delete stale temp file $temp")
        }
        val start = SystemClock.elapsedRealtime()
        var bytesCopied = 0L
        try {
            Assets.open(context.assets, assetPath).use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(1 shl 20)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        total += read.toLong()
                    }
                    output.flush()
                    output.fd.sync()
                    bytesCopied = total
                }
            }
        } catch (e: IOException) {
            temp.delete()
            throw TtsSetupException("copying asset '$assetPath' failed: ${e.message}", e)
        }
        if (bytesCopied != expectedBytes) {
            temp.delete()
            throw TtsSetupException(
                "asset '$assetPath' is $bytesCopied bytes, expected $expectedBytes. " +
                    "Wrong asset staged (B-group mel2wav is 92,651,844 B, A-group is 92,655,273 B)."
            )
        }
        if (config.verifyModelSha256) {
            val actual = sha256(temp)
            if (actual != expectedSha256) {
                temp.delete()
                throw TtsSetupException(
                    "asset '$assetPath' sha256=$actual, expected $expectedSha256"
                )
            }
        }
        if (target.exists() && !target.delete()) {
            temp.delete()
            throw TtsSetupException("cannot replace $target")
        }
        if (!temp.renameTo(target)) {
            temp.delete()
            throw TtsSetupException("cannot rename $temp to $target")
        }
        val elapsed = SystemClock.elapsedRealtime() - start
        Log.i(
            TtsConfig.TAG,
            "materialised $assetPath -> $target (${expectedBytes / 1024 / 1024} MB) in $elapsed ms"
        )
        return target
    }

    internal fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    }

    private fun readFloat(result: OrtSession.Result, name: String, expectedShape: LongArray): FloatArray {
        val optional = result.get(name)
        if (!optional.isPresent) {
            val available = result.map { it.key }.joinToString(",")
            throw TtsSynthesisException("output '$name' missing from OrtSession.Result (have: $available)")
        }
        val value: OnnxValue = optional.get()
        val tensor = value as? OnnxTensor
            ?: throw TtsSynthesisException("output '$name' is ${value.javaClass.simpleName}, expected OnnxTensor")
        val info = tensor.info as? TensorInfo
            ?: throw TtsSynthesisException("output '$name' has no TensorInfo")
        if (info.type != OnnxJavaType.FLOAT) {
            throw TtsSynthesisException(
                "output '$name' dtype is ${info.type}, expected FLOAT. " +
                    "A float16 export needs a Kotlin-side conversion this code does not have."
            )
        }
        val shape = info.shape
        if (shape.size != expectedShape.size) {
            throw TtsSynthesisException(
                "output '$name' rank ${shape.size}, expected ${expectedShape.size} " +
                    "(got ${shape.contentToString()}, expected ${expectedShape.contentToString()})"
            )
        }
        var elements = 1L
        for (dimension in shape.indices) {
            if (expectedShape[dimension] > 0 && shape[dimension] != expectedShape[dimension]) {
                throw TtsSynthesisException(
                    "output '$name' dimension $dimension is ${shape[dimension]}, " +
                        "expected ${expectedShape[dimension]} (got ${shape.contentToString()})"
                )
            }
            elements *= shape[dimension]
        }
        if (elements <= 0 || elements > Int.MAX_VALUE) {
            throw TtsSynthesisException("output '$name' has implausible element count $elements")
        }
        val out = FloatArray(elements.toInt())
        tensor.floatBuffer.get(out)
        return out
    }

    /** Input/output signature of one graph, used to fail fast on the wrong export. */
    private class IoContract(
        val label: String,
        val inputs: Map<String, OnnxJavaType>,
        val inputRanks: Map<String, Int>,
        val outputs: Map<String, OnnxJavaType>,
        val outputRanks: Map<String, Int>,
    ) {
        fun validate(session: OrtSession) {
            val actualInputs = session.inputNames
            if (actualInputs != inputs.keys) {
                throw TtsSetupException(
                    "$label input names are $actualInputs, expected ${inputs.keys}. " +
                        "The three-stage encp/dp export or the B-group mel2wav (which takes g " +
                        "instead of sid) cannot be used with this wrapper."
                )
            }
            val actualOutputs = session.outputNames
            if (actualOutputs != outputs.keys) {
                throw TtsSetupException(
                    "$label output names are $actualOutputs, expected ${outputs.keys}"
                )
            }
            for ((name, expectedType) in inputs) {
                val node = session.inputInfo[name]
                    ?: throw TtsSetupException("$label has no input info for '$name'")
                val info = node.info as? TensorInfo
                    ?: throw TtsSetupException("$label input '$name' is not a dense tensor")
                if (info.type != expectedType) {
                    throw TtsSetupException(
                        "$label input '$name' dtype is ${info.type}, expected $expectedType"
                    )
                }
                val expectedRank = inputRanks[name] ?: continue
                if (info.shape.size != expectedRank) {
                    throw TtsSetupException(
                        "$label input '$name' rank ${info.shape.size}, expected $expectedRank"
                    )
                }
                Log.i(
                    TtsConfig.TAG,
                    "$label input $name ${info.type} shape=${info.shape.contentToString()} " +
                        "dims=${info.dimensionNames.contentToString()}"
                )
            }
            for ((name, expectedType) in outputs) {
                val node = session.outputInfo[name]
                    ?: throw TtsSetupException("$label has no output info for '$name'")
                val info = node.info as? TensorInfo
                    ?: throw TtsSetupException("$label output '$name' is not a dense tensor")
                if (info.type != expectedType) {
                    throw TtsSetupException(
                        "$label output '$name' dtype is ${info.type}, expected $expectedType"
                    )
                }
                val expectedRank = outputRanks[name] ?: continue
                if (info.shape.size != expectedRank) {
                    throw TtsSetupException(
                        "$label output '$name' rank ${info.shape.size}, expected $expectedRank"
                    )
                }
            }
        }
    }

    /** text2dur outputs, channel-major: m_p[channel * T + token]. */
    data class Encoded(
        val tokens: Int,
        val mP: FloatArray,
        val logsP: FloatArray,
        val xMask: FloatArray,
        val logw: FloatArray,
    )

    private companion object {
        val TEXT2DUR_CONTRACT = IoContract(
            label = "text2dur",
            inputs = mapOf(
                "x" to OnnxJavaType.INT64,
                "x_lengths" to OnnxJavaType.INT64,
                "sid" to OnnxJavaType.INT64,
            ),
            inputRanks = mapOf("x" to 2, "x_lengths" to 1, "sid" to 1),
            outputs = mapOf(
                "m_p" to OnnxJavaType.FLOAT,
                "logs_p" to OnnxJavaType.FLOAT,
                "x_mask" to OnnxJavaType.FLOAT,
                "logw" to OnnxJavaType.FLOAT,
            ),
            outputRanks = mapOf("m_p" to 3, "logs_p" to 3, "x_mask" to 3, "logw" to 3),
        )

        val MEL2WAV_CONTRACT = IoContract(
            label = "mel2wav",
            inputs = mapOf(
                "z_p" to OnnxJavaType.FLOAT,
                "y_mask" to OnnxJavaType.FLOAT,
                "sid" to OnnxJavaType.INT64,
            ),
            inputRanks = mapOf("z_p" to 3, "y_mask" to 3, "sid" to 1),
            outputs = mapOf("audio" to OnnxJavaType.FLOAT),
            outputRanks = mapOf("audio" to 3),
        )
    }
}

/**
 * Host-side stages that are deliberately NOT part of the ONNX graphs
 * (SPEC section 5). Kept here so the tensor layout and the maths that consumes
 * it are in one file and cannot drift apart.
 */
object VitsAlign {

    /**
     * w_ceil[t] = max(ceil(exp(logw[t]) * x_mask[t] * length_scale), 1).
     *
     * The max(...,1) is mandatory: exp(logw) can be below 1, ceil would give 0
     * and a token would contribute no frames (audio gets truncated). x_mask is
     * 1.0 everywhere for this model but comes from the graph, so it is applied
     * rather than assumed. NaN/Inf are mapped to 0 first, like numpy.nan_to_num.
     */
    fun wCeil(logw: FloatArray, xMask: FloatArray, tokens: Int, lengthScale: Float): IntArray {
        if (tokens <= 0) throw TtsSynthesisException("wCeil called with tokens=$tokens")
        if (logw.size < tokens || xMask.size < tokens) {
            throw TtsSynthesisException(
                "wCeil needs $tokens values, got logw=${logw.size} x_mask=${xMask.size}"
            )
        }
        val w = IntArray(tokens)
        for (t in 0 until tokens) {
            val raw = exp(logw[t].toDouble()) * xMask[t].toDouble() * lengthScale.toDouble()
            val safe = if (raw.isNaN() || raw.isInfinite()) 0.0 else raw
            w[t] = max(1, ceil(safe).toInt())
        }
        return w
    }

    /**
     * np.repeat(m_p, w_ceil, axis=time) then add noise, channel-major.
     *
     * Layout is the critical part: index = channel * frames + frame, matching
     * the [1,192,Y] tensor (channel-major), not [Y,192]. The RNG is consumed in
     * the SAME channel-major flat order as the ArkTS loop
     * `for d in 0..191: for t in 0..Y-1`, which is what makes a PC run and an
     * Android run comparable sample by sample (modulo libm differences).
     */
    fun expandAndNoise(
        mP: FloatArray,
        logsP: FloatArray,
        wCeil: IntArray,
        tokens: Int,
        frames: Int,
        noiseScale: Float,
        gauss: Gauss?,
    ): FloatArray {
        if (tokens <= 0 || frames <= 0) {
            throw TtsSynthesisException("expandAndNoise tokens=$tokens frames=$frames")
        }
        if (mP.size != TtsConfig.HIDDEN_DIM * tokens || logsP.size != TtsConfig.HIDDEN_DIM * tokens) {
            throw TtsSynthesisException(
                "expandAndNoise expected 192*$tokens floats per tensor, " +
                    "got m_p=${mP.size} logs_p=${logsP.size}"
            )
        }
        if (wCeil.size != tokens) {
            throw TtsSynthesisException("wCeil has ${wCeil.size} entries, expected $tokens")
        }
        val total = TtsConfig.HIDDEN_DIM * frames
        val mExpanded = FloatArray(total)
        val logsExpanded = FloatArray(total)
        var position = 0
        for (t in 0 until tokens) {
            val repeats = wCeil[t]
            for (k in 0 until repeats) {
                for (channel in 0 until TtsConfig.HIDDEN_DIM) {
                    val source = channel * tokens + t
                    val destination = channel * frames + position
                    mExpanded[destination] = mP[source]
                    logsExpanded[destination] = logsP[source]
                }
                position += 1
            }
        }
        if (position != frames) {
            throw TtsSynthesisException(
                "w_ceil sums to $position frames but z_p was sized for $frames"
            )
        }
        val zP = FloatArray(total)
        if (noiseScale == 0.0f) {
            mExpanded.copyInto(zP)
            return zP
        }
        val rng = gauss ?: throw TtsSynthesisException("gauss is required when noiseScale != 0")
        val scale = noiseScale.toDouble()
        for (index in zP.indices) {
            zP[index] = (mExpanded[index] + rng.next() * exp(logsExpanded[index].toDouble()) * scale).toFloat()
        }
        return zP
    }

    /** frames -> samples; the model guarantees an exact integer relation. */
    fun samplesFor(frames: Int): Long = frames.toLong() * TtsConfig.HOP_LENGTH.toLong()

    /**
     * 1:1 port of the xorshift32 + Box-Muller generator used by VitsEngine.ets and
     * probe\run_tts.py (class Gauss). Do not swap in java.util.Random: the point of
     * this generator is that a fixed seed reproduces the same sequence on PC and
     * device, so a numeric mismatch means a layout bug rather than noise.
     *
     * Note: cos/sqrt/ln come from the platform libm, so PC and Android produce
     * values that agree to float32 precision but are not guaranteed bit-identical.
     */
    class Gauss(seed: Long = TtsConfig.GAUSS_SEED) {

        private var state: Long

        init {
            val masked = seed and 0xFFFFFFFFL
            state = if (masked == 0L) 123456789L else masked
        }

        fun next(): Double {
            var s = state
            s = (s xor (s shl 13)) and 0xFFFFFFFFL
            s = (s xor (s ushr 17)) and 0xFFFFFFFFL
            s = (s xor (s shl 5)) and 0xFFFFFFFFL
            state = s
            val u1 = ((s ushr 8) + 0.5) / 16777216.0

            var s2 = (s xor 0x9E3779B9L) and 0xFFFFFFFFL
            s2 = (s2 xor (s2 shl 13)) and 0xFFFFFFFFL
            s2 = (s2 xor (s2 ushr 17)) and 0xFFFFFFFFL
            s2 = (s2 xor (s2 shl 5)) and 0xFFFFFFFFL
            val u2 = ((s2 ushr 8) + 0.5) / 16777216.0

            return sqrt(-2.0 * ln(u1)) * cos(2.0 * Math.PI * u2)
        }
    }
}

// ---------------------------------------------------------------- statistics

internal fun mean(values: FloatArray): Double {
    if (values.isEmpty()) return 0.0
    var sum = 0.0
    for (value in values) sum += value.toDouble()
    return sum / values.size
}

internal fun minValue(values: FloatArray): Double {
    if (values.isEmpty()) return 0.0
    var result = values[0].toDouble()
    for (value in values) if (value < result) result = value.toDouble()
    return result
}

internal fun maxValue(values: FloatArray): Double {
    if (values.isEmpty()) return 0.0
    var result = values[0].toDouble()
    for (value in values) if (value > result) result = value.toDouble()
    return result
}

internal fun peak(values: FloatArray): Double {
    var result = 0.0
    for (value in values) {
        val magnitude = abs(value.toDouble())
        if (magnitude > result) result = magnitude
    }
    return result
}

internal fun rms(values: FloatArray): Double {
    if (values.isEmpty()) return 0.0
    var sum = 0.0
    for (value in values) {
        val sample = value.toDouble()
        sum += sample * sample
    }
    return sqrt(sum / values.size)
}

internal fun format(value: Double): String = String.format(java.util.Locale.US, "%.6f", value)
