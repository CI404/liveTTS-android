package com.livetts.android.tts

import android.content.res.AssetManager
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * Numbers and asset paths for the HK416 two-stage VITS pipeline.
 *
 * Every numeric value below is either
 *   (a) read back from the ONNX graphs / reference tensors by `probe\inspect_onnx.py`, or
 *   (b) recorded in `E:\liveTTS\vits\meta.json`, or
 *   (c) measured by `probe\run_tts.py` on the reference sentence.
 * The evidence column in `docs\tts\SPEC.md` section 2 maps each one to its source.
 *
 * Do NOT replace these with "looks about right" values. In particular:
 *  - SAMPLE_RATE / HOP_LENGTH are a hard integer contract: audio_len == frames * 256.
 *  - SID is fixed to 0. sid=2 is a degenerate model output (logw mean 0.0072 vs 0.6084,
 *    100 frames vs 212 for the same sentence), see SPEC section 9 pitfall 5.
 */
object TtsConfig {

    /** 22050 Hz, mono, float32. From meta.json and from the WAV written by run_tts.py. */
    const val SAMPLE_RATE: Int = 22050

    /** frames -> samples multiplier. Measured: 212 frames -> 54272 samples, exactly. */
    const val HOP_LENGTH: Int = 256

    /** Channel count of m_p / logs_p / z_p (dim 1 of the [1,192,T] tensors). */
    const val HIDDEN_DIM: Int = 192

    /** HK416. 0..2 are the three rows of net.emb_g.weight; only 0 is enabled. */
    const val DEFAULT_SID: Int = 0

    /** Default length_scale. meta.json `duration_mode: builtin`; durations.json says 1.0. */
    const val LENGTH_SCALE: Float = 1.0f

    /** Standard VITS noise_scale, matches the HarmonyOS engine default. 0 = deterministic. */
    const val NOISE_SCALE: Float = 0.667f

    /** Seed used by probe\run_tts.py so PC output can be compared with the device. */
    // TODO(product): decide whether every utterance should use the same seed.
    // Fixed seed = reproducible output (good for debugging), but identical noise
    // pattern across sentences. SPEC section 5.3 does not settle this.
    const val GAUSS_SEED: Long = 0x12345678L

    /** meta.json add_blank: every phoneme id is surrounded by the blank id 0. */
    const val ADD_BLANK: Boolean = true

    /** Number of entries in meta.json `symbols` for HK416 (verified one by one). */
    const val SYMBOL_COUNT_HK416: Int = 52

    /** SPEC section 6.7: fewer than 2 real phonemes is noise, not speech. */
    const val MIN_SPEAKABLE_TOKENS: Int = 2

    /** probe\run_tts.py parity: y_len below this triggers VitsEngine.ets' heuristic. */
    const val SHORT_INPUT_FRAMES: Int = 16

    /** TtsText.split hard limit (TtsText.ets MAX_CHARS). */
    const val MAX_TEXT_CHARS: Int = 40

    /** Silence inserted between sentences by TtsText.ets (split + GAP_MS). */
    const val GAP_MS: Int = 450

    /** PC probe: 4 threads was the price/performance knee for mel2wav. */
    const val DEFAULT_INTRA_OP_THREADS: Int = 4

    /** mel2wav is a single serial graph; extra inter-op threads do nothing. */
    const val DEFAULT_INTER_OP_THREADS: Int = 1

    // ---------------------------------------------------------------------
    // Asset paths.
    //
    // The current APK stages the two ONNX files under `assets/vits/onnx/` with
    // the source names (`hk416.text2dur.onnx` / `hk416.mel2wav.onnx`) because
    // that is what `app/build.gradle.kts` `stageExternalAssets` already does.
    // This differs from the card-oriented layout proposed in SPEC section 0.3
    // (`onnx/<cardId>/{text2dur,mel2wav}.onnx`).
    // TODO(multi-card): once the .lcard reader lands, resolve these paths from
    // the card's meta.json instead of these constants (see INTEGRATION.md).
    // ---------------------------------------------------------------------
    const val ASSET_META: String = "vits/meta.json"
    const val ASSET_ACCENT_DICT: String = "vits/tts/accent_dict.json"
    const val ASSET_KANA_TABLE: String = "vits/tts/kana_phoneme.json"
    /**
     * RC04 DS-11：中文 G2P 词典（词/单字 → 带调拼音，音节 → [声母, 韵母]）。
     * 与鸿蒙 `rawfile/g2p/zh_dict.json` 同一份文件，由 `stageExternalAssets` 从
     * `entry/src/main/resources/rawfile/g2p/zh_dict.json` 复制到 APK assets 的这里。
     * 中文卡（如 furina_zh_v3）卡内不自带词典，运行时从 APK assets 读取。
     */
    const val ASSET_ZH_DICT: String = "vits/tts/zh_dict.json"
    const val ASSET_TEXT2DUR: String = "vits/onnx/hk416.text2dur.onnx"
    const val ASSET_MEL2WAV: String = "vits/onnx/hk416.mel2wav.onnx"

    // ---------------------------------------------------------------------
    // Integrity data for the two shipped models (SHA256 measured on the
    // source files in E:\liveTTS\vits\onnx\v2\ on 2026-12-11).
    // Only used when TtsRuntimeConfig.verifyModelSha256 is true, because hashing
    // 115 MB on every cold start costs time on a phone.
    // ---------------------------------------------------------------------
    const val TEXT2DUR_BYTES: Long = 28_245_258L
    const val MEL2WAV_BYTES: Long = 92_655_273L
    const val TEXT2DUR_SHA256: String =
        "74D9E5D2182C7BCB9E64147DCFC61FDEA3AD416D61C3CB666F2F0B74460B91B3"
    const val MEL2WAV_SHA256: String =
        "7CF5E40B755A35FE268EE76CE3219B25C9DCDB9FE7908EC78E6343167BD1CECE"

    /** App-private directory the assets are copied to before OrtSession creation. */
    const val MODEL_DIR: String = "tts-models"

    const val TAG: String = "LivettsTts"

    fun modelFile(filesDir: java.io.File, assetPath: String): java.io.File =
        java.io.File(java.io.File(filesDir, MODEL_DIR), assetPath.substringAfterLast('/'))
}

/**
 * meta.json as shipped inside a character card, restricted to the fields the
 * Android runtime actually needs. Strings keep the card-relative names
 * ("text2dur.ms"); converting them to APK asset paths is the caller's job.
 */
data class VitsMeta(
    val name: String,
    val sampleRate: Int,
    val hopLength: Int,
    val addBlank: Boolean,
    val nSpeakers: Int,
    val symbols: List<String>,
    val g2pType: String,
    val accentDict: String,
    val kanaTable: String,
    /** 中文词典的卡内相对路径（可选；缺省 = 卡内 `tts/zh_dict.json` 或 APK assets）。 */
    val zhDict: String = "",
    val modelText2Dur: String?,
    val modelMel2Wav: String?,
    val modelEncp: String?,
    val modelDp: String?,
    val durationMode: String,
) {

    /**
     * Pipeline selection is by FIELD PRESENCE, never by file name
     * (SPEC section 0.2). HK416 has only text2dur + mel2wav, so it is TWO_STAGE.
     */
    val pipeline: Pipeline
        get() = when {
            modelEncp != null && modelDp != null && modelMel2Wav != null -> Pipeline.THREE_STAGE
            modelText2Dur != null && modelMel2Wav != null -> Pipeline.TWO_STAGE
            else -> throw TtsSetupException(
                "meta.json cannot decide a pipeline: " +
                    "text2dur=$modelText2Dur mel2wav=$modelMel2Wav " +
                    "encp=$modelEncp dp=$modelDp"
            )
        }

    /** IPA character -> symbol id, built from the card's own symbol table. */
    val symbolToId: Map<String, Int> by lazy {
        symbols.withIndex().associate { (index, symbol) -> symbol to index }
    }

    companion object {
        fun load(assets: AssetManager, assetPath: String = TtsConfig.ASSET_META): VitsMeta =
            fromJson(Assets.readText(assets, assetPath))

        fun fromJson(json: String): VitsMeta {
            val root = try {
                JSONObject(json)
            } catch (e: Exception) {
                throw TtsSetupException("meta.json is not a JSON object: ${e.message}", e)
            }
            val symbolsJson = root.optJSONArray("symbols")
                ?: throw TtsSetupException("meta.json has no `symbols` array")
            val symbols = ArrayList<String>(symbolsJson.length())
            for (i in 0 until symbolsJson.length()) {
                symbols.add(symbolsJson.getString(i))
            }
            if (symbols.isEmpty()) {
                throw TtsSetupException("meta.json `symbols` is empty")
            }
            return VitsMeta(
                name = root.optString("name", "unknown"),
                sampleRate = root.optInt("sample_rate", TtsConfig.SAMPLE_RATE),
                hopLength = root.optInt("hop_length", TtsConfig.HOP_LENGTH),
                addBlank = root.optBoolean("add_blank", TtsConfig.ADD_BLANK),
                nSpeakers = root.optInt("n_speakers", 1),
                symbols = symbols,
                g2pType = root.optString("g2p_type", ""),
                accentDict = root.optString("accent_dict", ""),
                kanaTable = root.optString("kana_table", ""),
                zhDict = root.optString("zh_dict", ""),
                modelText2Dur = root.optString("model_text2dur", "").ifEmpty { null },
                modelMel2Wav = root.optString("model_mel2wav", "").ifEmpty { null },
                modelEncp = root.optString("model_encp", "").ifEmpty { null },
                modelDp = root.optString("model_dp", "").ifEmpty { null },
                durationMode = root.optString("duration_mode", ""),
            )
        }
    }
}

enum class Pipeline { TWO_STAGE, THREE_STAGE }

/**
 * Runtime knobs. Defaults are the validated PC probe values; do not tune them
 * per call site, pass a copy into `TtsEngine.create` / `OnnxTts`.
 */
data class TtsRuntimeConfig(
    val text2DurAsset: String = TtsConfig.ASSET_TEXT2DUR,
    val mel2WavAsset: String = TtsConfig.ASSET_MEL2WAV,
    val intraOpThreads: Int = TtsConfig.DEFAULT_INTRA_OP_THREADS,
    val interOpThreads: Int = TtsConfig.DEFAULT_INTER_OP_THREADS,
    val sid: Int = TtsConfig.DEFAULT_SID,
    val lengthScale: Float = TtsConfig.LENGTH_SCALE,
    val noiseScale: Float = TtsConfig.NOISE_SCALE,
    val gaussSeed: Long = TtsConfig.GAUSS_SEED,
    val symbolCount: Int = TtsConfig.SYMBOL_COUNT_HK416,
    val verifyModelSha256: Boolean = false,
    val enableShortInputFallback: Boolean = true,
) {
    init {
        // sid is a hard input to both graphs. 1 changes prosody, 2 is degenerate.
        require(sid == TtsConfig.DEFAULT_SID) {
            "sid=$sid is not enabled: probe showed sid=1 changes prosody and sid=2 " +
                "degenerates to 100 frames / logw mean 0.0072 (SPEC section 9 pitfall 5)"
        }
        require(intraOpThreads >= 1) { "intraOpThreads must be >= 1" }
        require(interOpThreads >= 1) { "interOpThreads must be >= 1" }
        require(lengthScale > 0f) { "lengthScale must be > 0" }
        require(noiseScale >= 0f) { "noiseScale must be >= 0" }
        require(symbolCount >= 2) { "symbolCount must be >= 2" }
    }
}

/** Configuration / asset / model-contract problem. Fail loudly, never synthesise silence. */
open class TtsSetupException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** ORT threw, or an output tensor violated the contract in docs/tts/ONNX_IO.md. */
open class TtsSynthesisException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Asset reading with one job: when a required file is missing, say which path
 * and how to stage it, instead of a bare FileNotFoundException deep in a thread.
 */
internal object Assets {

    fun open(assets: AssetManager, path: String): InputStream =
        try {
            assets.open(path)
        } catch (e: FileNotFoundException) {
            throw TtsSetupException(
                "APK asset '$path' is missing. Stage it in app/build.gradle.kts " +
                    "`stageExternalAssets` (see docs/tts/kotlin/GRADLE_SNIPPET.md section 5) " +
                    "and rebuild. The current staging only copies vits/onnx/*.onnx.",
                e
            )
        } catch (e: IOException) {
            throw TtsSetupException("cannot open APK asset '$path': ${e.message}", e)
        }

    fun readText(assets: AssetManager, path: String): String =
        open(assets, path).use { input ->
            try {
                input.reader(Charsets.UTF_8).readText()
            } catch (e: IOException) {
                throw TtsSetupException("cannot read APK asset '$path': ${e.message}", e)
            }
        }
}
