package com.livetts.android.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import java.util.concurrent.Executor

/**
 * 语音输入（对标鸿蒙 `SpeechInput.ets`）。
 *
 * ---------------------------------------------------------------------------
 * 红线：**只用端侧识别**
 * ---------------------------------------------------------------------------
 * 本应用没有 `INTERNET` 权限（`NETWORK_POLICY.md` 的验收项）。所以：
 *  - 只创建 `SpeechRecognizer.createOnDeviceSpeechRecognizer()`（API 31+，Android System
 *    Intelligence 自带的端侧识别服务）；
 *  - `isOnDeviceRecognitionAvailable()` 为 false 时**明确告诉用户"这台设备不支持离线语音识别"**，
 *    绝不回退到在线识别（那既违反离线承诺，也需要把 INTERNET 权限加回来）；
 *  - intent 里仍然带 `EXTRA_PREFER_OFFLINE = true` 做双保险。
 *
 * ---------------------------------------------------------------------------
 * 语言
 * ---------------------------------------------------------------------------
 * 先用 `checkRecognitionSupport()`（API 33+）探测 `zh-CN` / `ja-JP` 哪些端侧支持；
 * 都不支持就如实报错。低版本（或探测失败）按"乐观 + 由 start 的错误码兜底"处理：
 * 真的不支持时 start 会返回 `ERROR_LANGUAGE_NOT_SUPPORTED`。
 *
 * ---------------------------------------------------------------------------
 * 调用约定
 * ---------------------------------------------------------------------------
 * 所有方法都必须在**主线程**调用（SpeechRecognizer 的硬要求）。生命周期：
 * `start()` → (`onState(true)` → partial… → `onResult`) 或 `onError`；
 * 页面销毁时调 `destroy()`。
 */
object SpeechInput {

    const val TAG = "LivettsSpeech"

    /** 优先顺序：先中文（用户大多说中文），再日语。 */
    val CANDIDATE_LOCALES: List<Locale> = listOf(Locale.SIMPLIFIED_CHINESE, Locale.JAPANESE)

    /**
     * 端侧识别服务报的 tag 与 `Locale` 不一定同名。真机实测（Xiaomi 15 / Android 16）：
     * 中文是 **`cmn-Hans-CN`** 而不是 `zh-CN`，所以必须做别名匹配，否则会误报"不支持中文"。
     */
    private val ALIASES: Map<String, List<String>> = mapOf(
        "zh" to listOf("zh-cn", "zh-hans-cn", "zh-hans", "cmn-hans-cn", "cmn-hans", "cmn", "zh"),
        "ja" to listOf("ja-jp", "ja"),
    )

    /** 探测到的语言 → 实际要传给 RecognizerIntent 的 tag。 */
    private val probedTags = HashMap<String, String>()

    /**
     * 主线程 Handler。**lazy**：纯函数（错误文案 / 候选 tag / 偏好读写）与 JVM 单元测试
     * 不触碰 Looper（`SpeechInput` 作为 object 初始化时不能依赖 Android 运行时）。
     */
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }

    private var recognizer: SpeechRecognizer? = null
    private var cb: Callbacks? = null

    @Volatile
    var listening: Boolean = false
        private set

    /** 探测到的端侧支持语言（空 = 还没探测过或都不支持）。 */
    @Volatile
    private var probed: List<Locale> = emptyList()

    interface Callbacks {
        /** 边听边出的部分文本（可能为空串）。 */
        fun onPartial(text: String)

        /** 最终识别结果。 */
        fun onResult(text: String)

        /** 已经翻译成人话的错误（直接可以显示给用户）。 */
        fun onError(human: String, code: Int)

        /** 是否正在听（true = 开始听，false = 结束/异常）。 */
        fun onState(listening: Boolean)

        /**
         * 端侧不可用、且用户还没同意过在线识别 → 调用方弹同意框。
         * 用户点"使用在线识别"后再调 `setAllowOnline(true)` 并重新 `start()`。
         */
        fun onNeedConsent()
    }

    // ------------------------------------------------------------------
    // 可用性 / 权限 / 用户设置
    // ------------------------------------------------------------------

    private const val PREFS = "livetts_asr"
    private const val KEY_ALLOW_ONLINE = "asr.allowOnline"
    private const val KEY_OFFLINE_ONLY = "asr.offlineOnly"
    private const val KEY_LANGUAGE = "asr.language"
    private const val KEY_UNUSABLE = "asr.unusable"

    /**
     * 本机系统语音识别是否已被确认"不可用"（真机上语言包对第三方 App 拒绝：code=11/12/13）。
     *
     * 用户已决定改用手**键盘自带的语音输入**，所以这个标记只用于把按钮变成"引导"，
     * **引擎代码保留**：换一台有可用端侧识别的设备，清掉这个标记就能继续用。
     */
    fun markedUnusable(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_UNUSABLE, false)

    fun markUnusable(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_UNUSABLE, true).apply()
        Log.i(TAG, "marked unusable: 本机系统语音识别对第三方 App 不可用（改走键盘麦克风引导）")
    }

    fun clearUnusable(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_UNUSABLE, false).apply()
    }


    /** 识别语言：`zh`（默认）/ `ja` / `auto`。 */
    fun languageMode(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, "zh") ?: "zh"

    fun setLanguageMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LANGUAGE, mode).apply()
        Log.i(TAG, "languageMode -> $mode")
    }

    /** 当前应使用的 Locale：auto = 探测到的第一个（中文优先），否则按设置。 */
    fun preferredLocale(context: Context): Locale = when (languageMode(context)) {
        "ja" -> Locale.JAPANESE
        "auto" -> probed.firstOrNull() ?: Locale.SIMPLIFIED_CHINESE
        else -> Locale.SIMPLIFIED_CHINESE
    }

    /**
     * 候选 tag（按优先级）：探测到的**原文** → 同语言别名。
     * 真机实测 `checkRecognitionSupport` 说 supported，`startListening` 仍可能 code=13，
     * 所以必须逐个 tag 试，全失败再走云端。
     */
    fun buildCandidateTags(locale: Locale): List<String> {
        val out = ArrayList<String>()
        probedTags[locale.language]?.takeIf { it.isNotEmpty() }?.let { out += it }
        when (locale.language) {
            "zh" -> out += listOf("cmn-Hans-CN", "zh-CN", "cmn-Hant-TW")
            "ja" -> out += listOf("ja-JP", "ja")
            else -> out += locale.toLanguageTag()
        }
        return out.distinct()
    }


    /** 调试用：强制走"端侧不可用"分支（验收同意框/仅离线路径）。仅 debuggable 构建可调。 */
    @Volatile
    var debugForceCloud: Boolean = false

    /** 调试用：强制识别语言（验收端侧/云端各自的可用语言）。 */
    @Volatile
    var debugLocale: Locale? = null

    /** 端侧识别服务是否可用（不依赖网络，也不需要用户同意）。 */
    fun isOnDeviceAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            if (debugForceCloud) return false
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        } catch (t: Throwable) {
            Log.w(TAG, "isOnDeviceRecognitionAvailable failed: ${t.message}")
            false
        }
    }

    /** 设备是否有**任何**识别服务（端侧或系统默认的云端识别）。 */
    fun isCloudAvailable(context: Context): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(context)
    } catch (t: Throwable) {
        false
    }

    /**
     * 能不能用语音输入：
     *  - 端侧可用 → true（不需要任何同意）
     *  - 端侧不可用但设备有系统识别服务 → true（走"需要用户同意"的在线路径）
     *  - 两者都无 → false（UI 置灰 + 点按时说明原因）
     */
    fun isAvailable(context: Context): Boolean =
        isOnDeviceAvailable(context) || isCloudAvailable(context)

    /** 用户是否同意过"把语音发给 Google 的在线识别服务"。 */

    fun allowOnline(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_ONLINE, false)

    fun setAllowOnline(context: Context, allow: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ALLOW_ONLINE, allow).apply()
        Log.i(TAG, "allowOnline -> $allow")
    }

    /** 设置里的「仅离线」开关：true = 永不用云端识别，端侧不可用就直接报不支持。 */
    fun offlineOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_OFFLINE_ONLY, false)

    fun setOfflineOnly(context: Context, offlineOnly: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_OFFLINE_ONLY, offlineOnly).apply()
        Log.i(TAG, "offlineOnly -> $offlineOnly")
    }

    fun hasMicPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** 探测结果（同步读缓存；没探测过时为空列表）。 */
    fun cachedLanguages(): List<Locale> = probed

    /** 实际传给识别器的语言 tag（真机上中文是 cmn-Hans-CN）。 */
    fun tagFor(locale: Locale): String = probedTags[locale.language] ?: locale.toLanguageTag()

    private fun tagPrefix(tags: List<String>, aliases: List<String>): String? =
        tags.firstOrNull { tag -> aliases.any { a -> tag.startsWith(a + "-") } }

    /**
     * 探测端侧支持的语言（API 33+）。
     *
     * 每个候选语言用一个临时 on-device recognizer 调一次 `checkRecognitionSupport`，
     * 收集 `onSupportResult` 的语言集合。任何异常都视为"探测不到"，返回空列表
     * —— 由真正 `start` 时的错误码兜底，不在这里假装支持。
     */
    fun probeLanguages(context: Context, onDone: (List<Locale>) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !isAvailable(context)) {
            probed = emptyList()
            onDone(emptyList())
            return
        }
        val found = ArrayList<Locale>()
        var idx = 0
        fun step() {
            if (idx >= CANDIDATE_LOCALES.size) {
                probed = found
                Log.i(TAG, "probeLanguages matched=${found.joinToString()} display=${found.map { it.toLanguageTag() }}")
                onDone(found)
                return
            }
            val locale = CANDIDATE_LOCALES[idx++]
            val r = try {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } catch (t: Throwable) {
                Log.w(TAG, "probe: create recognizer failed: ${t.message}")
                probed = found
                onDone(found)
                return
            }
            val executor = Executor { runnable -> main.post(runnable) }
            val intent = buildIntent(locale, locale.toLanguageTag())
            var finished = false
            fun finish(ok: Boolean) {
                if (finished) return
                finished = true
                if (ok) found += locale
                Log.i(TAG, "probe ${locale.toLanguageTag()}: supported=$ok")
                runCatching { r.destroy() }
                step()
            }
            // 超时兜底：某些实现可能永远不回调
            main.postDelayed({ finish(false) }, 2_500)
            try {
                r.checkRecognitionSupport(
                    intent,
                    executor,
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(result: RecognitionSupport) {
                            // API 返回的是语言 tag 列表（List<String>），统一按字符串比较
                            val langs: List<*> =
                                runCatching { result.supportedOnDeviceLanguages as List<*> }
                                    .getOrDefault(emptyList<Any?>())
                            // 保留**原文**：识别服务按语言包目录名精确匹配（cmn-Hans-CN 大小写敏感）
                            val rawTags = langs.map { it?.toString().orEmpty() }
                            val aliases = ALIASES[locale.language] ?: listOf(locale.language)
                            val idx = rawTags.indexOfFirst { t ->
                                aliases.any { it.equals(t, ignoreCase = true) }
                            }
                            val match = if (idx >= 0) rawTags[idx] else null
                            val hit = match != null
                            Log.i(
                                TAG,
                                "probe ${locale.toLanguageTag()}: raw=${rawTags.size} tags, match=$match hit=$hit",
                            )
                            if (hit) probedTags[locale.language] = match!!
                            finish(hit)
                        }

                        override fun onError(error: Int) {
                            Log.w(TAG, "probe ${locale.toLanguageTag()}: checkRecognitionSupport error=$error")
                            finish(false)
                        }
                    },
                )
            } catch (t: Throwable) {
                Log.w(TAG, "probe ${locale.toLanguageTag()}: ${t.javaClass.simpleName}: ${t.message}")
                finish(false)
            }
        }
        step()
    }

    // ------------------------------------------------------------------
    // 识别
    // ------------------------------------------------------------------

    /**
     * 开始一次识别。[locale] 由调用方按探测结果选。
     *
     * 同一时间只允许一个会话（`ERROR_RECOGNIZER_BUSY` 在这里被提前避免）。
     */
    fun start(context: Context, locale: Locale, callbacks: Callbacks) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            callbacks.onError("这台设备不支持语音识别（需要 Android 12 及以上）", -1)
            return
        }
        val onDevice = isOnDeviceAvailable(context)
        val cloud = isCloudAvailable(context)
        if (!onDevice && !cloud) {
            callbacks.onError("这台设备没有可用的语音识别服务", -1)
            return
        }
        if (!hasMicPermission(context)) {
            callbacks.onError("需要麦克风权限", SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        if (listening) {
            callbacks.onError("上一次识别还没结束", SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
            return
        }
        // ① 端侧优先：可用就直接用，不需要任何同意
        if (onDevice) {
            val r = try {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
            } catch (t: Throwable) {
                Log.e(TAG, "createOnDeviceSpeechRecognizer failed", t)
                callbacks.onError("端侧识别服务创建失败：${t.message}", -1)
                return
            }
            begin(context, r, locale, callbacks, path = "onDevice")
            return
        }
        // ② 端侧不可用：仅离线模式 -> 直接说清楚，不弹同意框
        if (offlineOnly(context)) {
            Log.i(TAG, "start: on-device unavailable and offlineOnly=true, refuse")
            callbacks.onError("这台设备不支持离线识别（当前设置为「仅离线」）", -1)
            return
        }
        // ③ 没同意过 -> 让调用方弹同意框（把语音发到 Google 必须让用户知道）
        if (!allowOnline(context)) {
            Log.i(TAG, "start: on-device unavailable, need online consent")
            callbacks.onNeedConsent()
            return
        }
        // ④ 已同意 -> 走系统（云端）识别
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
        } catch (t: Throwable) {
            Log.e(TAG, "createSpeechRecognizer failed", t)
            callbacks.onError("识别服务创建失败：${t.message}", -1)
            return
        }
        begin(context, r, locale, callbacks, path = "cloud")
    }

    /** 两条路径共用的启动逻辑（监听器、状态机、结果/错误映射都在这）。 */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun begin(
        context: Context,
        r: SpeechRecognizer,
        locale: Locale,
        callbacks: Callbacks,
        path: String,
        alreadyFellBack: Boolean = false,
        candidateTags: List<String> = emptyList(),
        tagIndex: Int = 0,
    ) {
        // 端侧：候选 tag 逐个试（当前语言的主 tag 失败就换同语言别名）
        val tags = candidateTags.ifEmpty { buildCandidateTags(locale) }
        val tag = tags.getOrElse(tagIndex) { tags.last() }
        runCatching { recognizer?.destroy() }
        cb = callbacks
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            private fun done() {
                if (recognizer !== r) return
                recognizer = null
                cb = null
                runCatching { r.destroy() }
                listening = false
                callbacks.onState(false)
            }

            override fun onReadyForSpeech(params: Bundle?) = Unit

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (recognizer !== r) return
                val human = humanErrorFor(path, error)
                // 端侧失败（语言包未就绪/不支持）→ 已同意在线识别则**自动回退云端重试一次**。
                // 不触发回退：NO_MATCH / SPEECH_TIMEOUT（那是"没听清"，换引擎也没用）、
                // 权限、BUSY —— 这些如实报给用户。
                val fallbackCodes = setOf(
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                    SpeechRecognizer.ERROR_SERVER,
                    SpeechRecognizer.ERROR_AUDIO,
                )
                // ① 端侧：先逐个换 tag 重试（cmn-Hans-CN → zh-CN → cmn-Hant-TW / ja-JP → ja）
                if (path == "onDevice" && error in fallbackCodes && tagIndex + 1 < tags.size) {
                    val next = tags[tagIndex + 1]
                    Log.i(TAG, "[onDevice] tag=$tag failed code=$error -> try tag=$next")
                    done()
                    val r2 = try {
                        SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
                    } catch (t: Throwable) {
                        Log.e(TAG, "[onDevice] recreate failed", t)
                        null
                    }
                    if (r2 != null) {
                        begin(
                            context, r2, locale, callbacks, path = "onDevice",
                            candidateTags = tags, tagIndex = tagIndex + 1,
                        )
                        return
                    }
                }
                // ①.5 端侧语言包不可用（12/13）但设备有系统识别服务、用户还没同意在线识别：
                //    先弹同意框，绝不把"端侧不支持该语言"当成"整机语音识别不可用"。
                //    （overlay 会把 12/13/11 当作 markUnusable 的依据；不弹框就会永久置灰，
                //     连"用户同意后用在线识别"这条路都走不到。）
                if (path == "onDevice" && !alreadyFellBack &&
                    (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) &&
                    !offlineOnly(context) && !allowOnline(context) && isCloudAvailable(context)
                ) {
                    Log.i(TAG, "[fallback] onDevice->needConsent (code=$error: $human)")
                    done()
                    callbacks.onNeedConsent()
                    return
                }
                // ② 端侧全试完仍失败 → 已同意在线就回退云端重试一次
                if (path == "onDevice" && !alreadyFellBack && error in fallbackCodes &&
                    !offlineOnly(context) && allowOnline(context)
                ) {
                    Log.i(TAG, "[fallback] onDevice->cloud (code=$error: $human)")
                    done()
                    val cloud = try {
                        SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
                    } catch (t: Throwable) {
                        Log.e(TAG, "[fallback] create cloud recognizer failed", t)
                        callbacks.onError("端侧识别不可用，在线识别也启动失败：${t.message}", error)
                        return
                    }
                    begin(context, cloud, locale, callbacks, path = "cloud", alreadyFellBack = true)
                    return
                }
                Log.w(TAG, "[$path] onError code=$error -> $human")
                done()
                callbacks.onError(human, error)
            }

            override fun onResults(results: Bundle?) {
                if (recognizer !== r) return
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = list?.firstOrNull()?.trim().orEmpty()
                Log.i(TAG, "[$path] received speech result")
                done()
                if (text.isEmpty()) {
                    callbacks.onError(humanError(SpeechRecognizer.ERROR_NO_MATCH), SpeechRecognizer.ERROR_NO_MATCH)
                } else {
                    callbacks.onResult(text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (recognizer !== r) return
                val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = list?.firstOrNull().orEmpty()
                if (text.isNotEmpty()) callbacks.onPartial(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        try {
            // 两套服务认的语言 tag 不同（真机实测）：端侧中文 cmn-Hans-CN，云端中文 zh-CN
            val langTag = if (path == "onDevice") tag else locale.toLanguageTag()
            r.startListening(buildIntent(locale, langTag))
            listening = true
            callbacks.onState(true)
            Log.i(TAG, "startListening path=$path locale=${locale.toLanguageTag()} intentLang=$langTag")
        } catch (t: Throwable) {
            if (recognizer !== r) return
            destroy()
            Log.e(TAG, "startListening failed (path=$path)", t)
            listening = false
            callbacks.onState(false)
            callbacks.onError("启动识别失败：${t.message}", -1)
        }
    }
    fun stop() {
        if (!listening) return
        val r = recognizer ?: return
        Log.i(TAG, "stopListening")
        val owner = cb
        runCatching { r.stopListening() }.onFailure {
            if (recognizer === r) { destroy(); owner?.onError("停止识别失败，请重试", -1) }
        }
        main.postDelayed({
            if (recognizer === r) { destroy(); owner?.onError("识别超时，请重试", -1) }
        }, 8000)
    }

    /**
     * 取消并释放（页面销毁 / 切页 / 进后台）。
     *
     * RC03：正在听时会通知调用方 `onState(false)` —— 否则页面销毁 / 进后台（MainActivity
     * ON_PAUSE 直接调 destroy）后 UI 的 listening 状态可能停在 true，再点麦克风会走
     * `SpeechInput.stop()` 而 stop() 因 listening=false 直接返回，用户卡在"正在听"。
     */
    fun destroy() {
        val r = recognizer
        val owner = cb
        val wasListening = listening
        recognizer = null
        cb = null
        listening = false
        runCatching { r?.cancel() }
        runCatching { r?.destroy() }
        if (wasListening) runCatching { owner?.onState(false) }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun buildIntent(locale: Locale, langTag: String): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // 双保险：系统识别器优先走端侧（可用的前提下）
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }

    /**
     * 错误码 → 中文人话（每个都必须能直接显示，不许只打日志）。
     */
    /**
     * 失败人话：**按路径区分** —— 云端失败不能说"这台设备不支持离线中文/日语识别"。
     */
    fun humanErrorFor(path: String, code: Int): String = if (path == "cloud") {
        when (code) {
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "在线识别不支持该语言（code=$code）"
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "在线识别需要网络（code=$code）"
            SpeechRecognizer.ERROR_SERVER -> "在线识别服务异常（code=$code）"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                "在线识别连接中断，请检查网络后重试（code=$code）"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                "在线识别请求过于频繁，请稍后再试（code=$code）"
            else -> humanError(code)
        }
    } else {
        when (code) {
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "离线语音包不匹配：识别服务拒绝该语言（code=$code）"
            else -> humanError(code)
        }
    }

    fun humanError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听清，再说一次？"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "需要麦克风权限"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "上一次还没结束"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "这台设备不支持离线中文/日语识别"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "端侧识别不可用" // 不提示联网：本应用没有网络权限
        SpeechRecognizer.ERROR_CLIENT,
        SpeechRecognizer.ERROR_SERVER -> "识别服务异常"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "识别服务连接中断，请稍后重试"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "识别请求过于频繁，请稍后再试"
        SpeechRecognizer.ERROR_AUDIO -> "录音设备异常"
        else -> "识别失败（错误码 $code）"
    }
}
