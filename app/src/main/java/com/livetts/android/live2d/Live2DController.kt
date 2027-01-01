package com.livetts.android.live2d

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import org.json.JSONObject

/**
 * Live2D 的 Kotlin 门面：把 `window.vits.*` 那一套（见 docs/live2d/WEBVIEW_BRIDGE.md）
 * 包成类型安全的方法，后续端到端串联（TTS 出声 -> 口型 / LLM 回复 -> 气泡）只依赖这个类。
 *
 * 三条硬约定（照抄 docs/assets/LIVE2D_BRIDGE.md）：
 *  1. 每条表达式都写成 `window.vits && window.vits.xxx(...)` —— 页面没就绪时静默跳过；
 *  2. 字符串参数一律用 [JSONObject.quote] 转义，不手写 esc；
 *  3. 所有 [WebView.evaluateJavascript] 都在主线程调用（接口内部自动切主线程）。
 *
 * 就绪前的调用**不会丢**：先进本地队列（上限 64 条），`vitsHost.onReady()` 到达后按序补发。
 * 这正是「等页面就绪再驱动」在门面层的落地，调用方不必自己关心时序。
 */
class Live2DController internal constructor(private val web: WebView) {

    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<String>()

    /** 页面侧 `vitsHost.onReady()` 是否已到达（模型加载成功、loading 已隐藏）。 */
    @Volatile
    var ready: Boolean = false
        private set

    /** 最近一次 onReady 距 onPageStarted 的毫秒数（首次与二次加载分别记录用）。 */
    @Volatile
    var lastReadyMs: Long = -1L
        private set

    /** onReady 到达次数（区分首次加载与 webView.reload() 后的二次加载）。 */
    @Volatile
    var readyCount: Int = 0
        private set

    @Volatile
    private var detached: Boolean = false

    // ------------------------------------------------------------------
    // 气泡（对应 app.js 的 sayBi / sayAccum）
    // ------------------------------------------------------------------

    /**
     * 双语气泡：主行中文 [zh]，副行日语 [jp]（app.js 的 `sayBi(zh, ja)`）。
     * [zh] 为空时主行显示 [jp]；[jp] 为空时不出副行。
     */
    fun say(jp: String, zh: String) {
        val mainText = if (zh.isBlank()) jp else zh
        val subText = if (zh.isBlank() || jp.isBlank()) "" else jp
        eval("window.vits && window.vits.sayBi(${quote(mainText)}, ${quote(subText)})")
    }

    /**
     * 边说边动嘴：显示双语气泡，并把整段音频包络一次性推给网页自驱口型
     * （app.js 的 `startLipSync`，避免 25 次/秒的桥调用）。包络来自 TTS 侧的 RMS 归一化结果。
     */
    fun sayWithLip(jp: String, zh: String, envelope: FloatArray, stepMs: Int = 20) {
        say(jp, zh)
        startLipSync(envelope, stepMs)
    }

    /** 流式累积一句日语（LLM 逐句出词时用；遇到双语气泡时 JS 侧会自己忽略）。 */
    fun sayAccum(jp: String) {
        eval("window.vits && window.vits.sayAccum(${quote(jp)})")
    }

    // ------------------------------------------------------------------
    // 口型 / 表情 / 动作 / 视图
    // ------------------------------------------------------------------

    /** 直接推一帧开口度 0..1（40 ms 一次的老路径）；连续推送建议改用 [startLipSync]。 */
    fun setMouth(level: Float) {
        val v = level.coerceIn(0f, 1f)
        eval("window.vits && window.vits.setMouth(${fmt(v)})")
    }

    /** 一次性推送整段包络，由页面按 [stepMs] 自驱。值会被 clamp 到 0..1。 */
    fun startLipSync(envelope: FloatArray, stepMs: Int = 20) {
        if (envelope.isEmpty()) return
        val json = envelopeToJson(envelope)
        eval("window.vits && window.vits.startLipSync(${quote(json)}, ${stepMs.coerceAtLeast(1)})")
    }

    fun stopLipSync() {
        eval("window.vits && window.vits.stopLipSync()")
    }

    /**
     * RC03 DS-05：清空气泡并隐藏（切卡 / 打断 / 清场用）。
     *
     * app.js / pmx.html 的 `showBubble('', '')` 是 no-op（空文本直接 return），所以不能用
     * `say("", "")` 清屏；这里直接操作两页共有的 `#bubble` / `#bubble-text` DOM。
     * 页面自己 4.2 s 的自动隐藏定时器仍在，稍后再次 add('hidden') 无副作用。
     */
    fun clearBubble() {
        eval(
            "(function(){try{" +
                "var b=document.getElementById('bubble'),t=document.getElementById('bubble-text');" +
                "if(t){t.innerHTML='';}" +
                "if(b){b.classList.add('hidden');}" +
                "return 'bubble:cleared';" +
                "}catch(e){return 'err:'+e;}})()"
        )
    }

    /**
     * RC03 DS-05：结束上一轮"角色表现"——停口型 + 清气泡 + 表情回 neutral。
     *
     * 切卡 / 打断时由编排层调用（配合停止 TTS 音频），防止旧角色的口型包络、气泡、表情
     * 残留到新角色身上。PMX / scene 页由页面侧的 window.vits 垫片安全降级。
     */
    fun resetSpeechPresentation() {
        stopLipSync()
        clearBubble()
        setMood("neutral")
    }

    /**
     * 情绪：angry / shy / happy / sad / neutral（约 3 秒后自动回落）。
     *
     * PMX / scene 页面可能没有 `window.vits.setMood`：用 `typeof ... === 'function'` 守卫，
     * 缺失时安全降级为 no-op，不影响气泡与对话。
     */
    fun setMood(name: String) {
        eval("(window.vits && typeof window.vits.setMood === 'function' ? window.vits.setMood(${quote(name)}) : undefined)")
    }

    /** 动作组：Idle / TapHead / TapBody（组名必须与卡内 model3.json 的 Motions 键一致）。 */
    fun playMotion(group: String, index: Int = 0) {
        eval("window.vits && window.vits.playMotion(${quote(group)}, $index)")
    }

    /** 手势缩放 0.4..4.0（在 JS 侧 clamp）。 */
    fun setScale(scale: Float) {
        eval("window.vits && window.vits.setScale(${floatArg(scale)})")
    }

    // ------------------------------------------------------------------
    // 渲染节流（性能）：目标帧率 + 暂停渲染
    // ------------------------------------------------------------------

    /**
     * 改渲染帧率上限（1..120，默认 30，由 `Live2DView(targetFps=)` 在首屏生效）。
     *
     * 背景：WebView 渲染进程全速跑（真机 ~120fps）会跟 llama.cpp / TTS 抢 CPU —— 实测
     * decode 从 111ms 掉到 178ms、1.67s 的音频播了 3.67s。30fps 对表情/口型完全够。
     */
    fun setTargetFps(fps: Int, onResult: ((String) -> Unit)? = null) {
        // 0 = 无上限（跟随屏幕刷新率，页面侧不设节流）；其余 1..240。
        val v = if (fps <= 0) 0 else fps.coerceIn(1, 240)
        eval("(window.__probe ? window.__probe.setTargetFps($v) : null)", onResult = onResult)
    }

    /**
     * 暂停 / 恢复渲染（幂等，重复调用不会报错）。
     *
     * 暂停 = PIXI ticker stop()：不再 requestAnimationFrame、不再更新模型、不再 draw，
     * CPU 占用回到接近 0；**画面保留最后一帧**（实测截图见 docs/live2d/screenshots/
     * 16_paused_keeps_frame.png）。恢复后口型/表情继续按当前状态驱动。
     *
     * 编排层可以在「LLM 生成期间」调用 `setRenderPaused(true)`、生成结束再 `false`。
     * JS 侧优先走正式接口 `window.vits.setRenderPaused`；页面没有这个入口时退回
     * `window.__probe.setRenderPaused`（诊断通道，A12 的兜底代码也依赖 __probe，别删）。
     */
    fun setRenderPaused(paused: Boolean, onResult: ((String) -> Unit)? = null) {
        val arg = if (paused) "true" else "false"
        eval(
            "(function(){" +
                "if (window.vits && typeof window.vits.setRenderPaused === 'function')" +
                " { return 'vits:' + window.vits.setRenderPaused($arg); }" +
                "if (window.__probe && typeof window.__probe.setRenderPaused === 'function')" +
                " { return 'probe:' + window.__probe.setRenderPaused($arg).paused; }" +
                "return 'none';" +
                "})()",
            onResult = onResult,
        )
    }

    /** 复位缩放与平移。 */
    fun reset() {
        eval("window.vits && window.vits.reset()")
    }

    /**
     * 运行时切换取景：`full`（整幅立绘完整可见）或 `bust`（半身特写）。
     *
     * 首屏取景走的是 [com.livetts.android.live2d.Live2DView] 的 `hint` 参数 + 页面 URL，
     * 不重载模型；这个方法是给「运行时切换」用的，走资产的 `reloadModel(url, hint)`，
     * 会重载一次模型（真机约 0.7 s）。
     */
    fun applyViewHint(hint: String, onResult: ((Boolean) -> Unit)? = null) {
        val h = if (hint == "bust") "bust" else "full"
        eval(
            "(function(){" +
                "window.LIVE2D_VIEW_HINT = '${h}';" +
                "if (!window.LIVE2D_MODEL_URL || !window.vits || !window.vits.reloadModel) return false;" +
                "return window.vits.reloadModel(window.LIVE2D_MODEL_URL, '${h}');" +
                "})()",
            onResult = { raw -> onResult?.invoke(raw.trim() == "true") },
        )
    }

    /**
     * 运行时换模型（角色卡）。[modelUrl] 是完整 model3.json 的 data URL，
     * [hint] 是取景提示 `bust` | `full`。这是唯一有返回值的 JS 入口（true/false）。
     */
    fun reloadModel(modelUrl: String, hint: String = "bust", onResult: ((Boolean) -> Unit)? = null) {
        eval(
            "window.vits && window.vits.reloadModel(${quote(modelUrl)}, ${quote(hint)})",
            onResult = { raw -> onResult?.invoke(raw.trim() == "true") },
        )
    }

    /**
     * 切到角色卡里的模型（A12 Phase 2）。
     *
     * [cardId] 是 manifest.id（也是 `filesDir/cards/<id>/` 的目录名），[entry] 是
     * model3.json **相对卡根目录**的路径（如 `live2d/xya.model3.json`）。
     *
     * URL 走虚拟域 `https://livetts.card/<id>/<entry>`，由 [Live2DView] 的
     * `shouldInterceptRequest` 直接从卡目录读盘（不需要 INTERNET 权限）。
     * model3.json 里的 moc3/贴图/动作都是**相对它自己所在目录**的，所以入口 URL 对了，
     * 其余资源会自动落到同一个虚拟域 —— **不要自己拼路径**。
     */
    fun reloadModelFromCard(
        cardId: String,
        entry: String,
        hint: String = "full",
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val rel = entry.trim().trimStart('/')
        if (cardId.isEmpty() || rel.isEmpty()) {
            Log.w(TAG, "reloadModelFromCard: empty cardId/entry")
            onResult?.invoke(false)
            return
        }
        val url = "https://livetts.card/$cardId/" + android.net.Uri.encode(rel, "/")
        Log.i(TAG, "reloadModelFromCard: $url")
        reloadModel(url, hint, onResult)
    }
    /** 切回资产里内置的那个模型（清 OVERRIDE 再 reload），对应 Index.ets:1854-1858 的写法。 */
    fun reloadBuiltinModel(onResult: ((Boolean) -> Unit)? = null) {
        eval(
            "window.LIVE2D_MODEL_URL_OVERRIDE = null;" +
                " if (window.vits && window.vits.reloadModel && window.LIVE2D_MODEL_URL)" +
                " { window.vits.reloadModel(window.LIVE2D_MODEL_URL); }",
            onResult = { raw -> onResult?.invoke(raw.trim() != "false") },
        )
    }

    // ------------------------------------------------------------------
    // 诊断（对应 assets/live2d/probe.js 的 window.__probe）
    // ------------------------------------------------------------------

    /** 读汇总信息（帧数 / 最近一帧的 ParamMouthOpenY / 参数存在性 / 原生调用计数）。 */
    fun probeInfo(onResult: (String) -> Unit) {
        // 返回对象而不是 JSON.stringify 的字符串：evaluateJavascript 会再 JSON 编码一次字符串，
        // 变成双层转义，原生侧还得 unquote。直接返回对象，回调拿到的就是 JSON 文本。
        eval("(window.__probe ? window.__probe.info() : null)", onResult = onResult)
    }

    /** 取走口型轨迹（只在变化 > 0.01 时记一条）并清零统计。 */
    fun drainLipTrace(onResult: (String) -> Unit) {
        eval("(window.__probe ? window.__probe.drain() : null)", onResult = onResult)
    }

    /** 一次性渲染快照（排查黑屏用）：GL 信息 + 模型变换 + 离屏像素统计。 */
    fun snapshot(onResult: (String) -> Unit) {
        eval("(window.__probe ? window.__probe.snapshot() : null)", onResult = onResult)
    }

    /**
     * App 内自抓：把 WebView 自己 draw 进 Bitmap 再存 PNG（绕开系统合成器/screencap）。
     * 只用于排查「屏幕黑但模型其实画了」这类问题；正式流程不要调用。
     */
    fun captureWebViewPng(file: java.io.File, onDone: (String) -> Unit) {
        main.post {
            try {
                val w = web
                if (w.width <= 0 || w.height <= 0) {
                    onDone("zero-size ${w.width}x${w.height}")
                    return@post
                }
                val bmp = android.graphics.Bitmap.createBitmap(
                    w.width, w.height, android.graphics.Bitmap.Config.ARGB_8888,
                )
                w.draw(android.graphics.Canvas(bmp))
                java.io.FileOutputStream(file).use { out ->
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
                onDone("ok ${w.width}x${w.height} ${file.length()}B")
            } catch (e: Exception) {
                onDone("fail ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** 逃生通道：任意 JS 表达式，回调是 JS 返回值的 JSON 字符串。 */
    fun evalRaw(js: String, onResult: ((String) -> Unit)? = null) {
        eval(js, onResult)
    }

    /**
     * 气泡下沿位置（占视口高度百分比，默认 17.5%）。产品默认值在页面里；
     * 这个方法只给自测/调试调（例如换屏幕比例后重新对头顶）。
     */
    fun setBubbleBottom(pct: Float, onResult: ((String) -> Unit)? = null) {
        eval(
            "(window.__probe && window.__probe.setBubbleBottom)" +
                " ? window.__probe.setBubbleBottom(${floatArg(pct)}) : 'na'",
            onResult = onResult,
        )
    }

    /** 气泡最大宽度（vw，默认 64；左右各留安全边避开右上角按钮）。诊断用。 */
    fun setBubbleWidth(vw: Int, onResult: ((String) -> Unit)? = null) {
        val v = vw.coerceIn(20, 96)
        eval(
            "(window.__probe && window.__probe.setBubbleWidth)" +
                " ? window.__probe.setBubbleWidth($v) : 'na'",
            onResult = onResult,
        )
    }

    // ------------------------------------------------------------------
    // 内部：主线程 + 就绪队列
    // ------------------------------------------------------------------

    private fun eval(js: String, onResult: ((String) -> Unit)? = null) {
        if (detached) return
        main.post {
            if (detached) return@post
            if (!ready) {
                if (pending.size < 64) pending.addLast(js)
                return@post
            }
            runCatching { web.evaluateJavascript(js, onResult) }
                .onFailure { Log.e(TAG, "evaluateJavascript failed: ${it.message}") }
        }
    }

    /** 由 [Live2DView] 在收到 `vitsHost.onReady()` 后调用：置位并补发排队命令。 */
    internal fun onWebReady(elapsedMs: Long) {
        // 计时与次数同步写入：调用方在同一个主线程回调里紧接着读，不能是「已 post 但还没跑」的状态
        lastReadyMs = elapsedMs
        readyCount += 1
        main.post {
            if (detached) return@post
            ready = true
            while (pending.isNotEmpty()) {
                runCatching { web.evaluateJavascript(pending.removeFirst(), null) }
                    .onFailure { Log.e(TAG, "flush failed: ${it.message}") }
            }
        }
    }

    /** 重新加载整个页面（测二次加载耗时 / 卡死时的兜底）。不受就绪门控，被队列挡住就完全没意义了。 */
    fun reloadPage() {
        if (detached) return
        main.post { runCatching { web.reload() } }
    }

    /** 由 [Live2DView] 在 WebView 销毁前调用。 */
    internal fun detach() {
        detached = true
        pending.clear()
        ready = false
    }

    private fun envelopeToJson(env: FloatArray): String {
        val sb = StringBuilder(env.size * 6)
        sb.append('[')
        for (i in env.indices) {
            if (i > 0) sb.append(',')
            val v = env[i].coerceIn(0f, 1f)
            sb.append(Math.round(v * 1000f) / 1000f)
        }
        sb.append(']')
        return sb.toString()
    }

    private fun fmt(v: Float): String {
        if (v.isNaN()) return "0"
        val r = Math.round(v * 1000f) / 1000f
        return if (r == r.toLong().toFloat()) r.toLong().toString() else r.toString()
    }

    private fun floatArg(v: Float): String = if (v.isNaN()) "1" else fmt(v)

    private fun quote(s: String): String = JSONObject.quote(s)

    companion object {
        const val TAG = "LivettsLive2D"
    }
}
