package com.livetts.android.live2d

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.livetts.android.core.live2d.VirtualLive2D
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Live2D 页面的阶段。READY 由 `vitsHost.onReady()` 驱动，不是 onPageFinished。 */
enum class Live2DPhase { INIT, LOADING, READY, ERROR }

/**
 * 用 Compose `AndroidView` 承载 Live2D 的 WebView。
 *
 * 页面：`file:///android_asset/live2d/index.html`（Android 侧薄入口页，脚本都指回 `assets/web/`）。
 * 资产：`assets/web/` 由 A1 的 `stageExternalAssets` 从**只读**的 `<assets-dir>` 打进来。
 *
 * 三条必须照做的时序（docs/assets/LIVE2D_BRIDGE.md §7）：
 *  1. `addJavascriptInterface(..., "vitsHost")` 必须在 `loadUrl` **之前**；
 *  2. 「就绪」只认 JS 主动回调的 `vitsHost.onReady()`，`onPageFinished` 只用来补轮询/打日志；
 *  3. 桥回调跑在 JavaBridge 线程（不是主线程）—— 一律 `Handler(mainLooper).post` 转主线程再动状态。
 *
 * 生命周期：`ON_PAUSE/ON_RESUME` 转发给 WebView；`ON_DESTROY` 与 Compose 的 onRelease 都走
 * [destroyOnce]（幂等），避免 WebView 泄漏。10 MB 的 `model_data.js` 同步解析期间浏览器不会
 * 绘制页面里的 loading 文案，所以加载指示由 Compose 这层盖在上面（用户看不到白屏）。
 *
 * @param hint 取景提示，`full`（默认，整幅立绘完整可见、纵向居中）或 `bust`（半身特写，
 *   资产的 `BUST_CROP_H=0.55` 在 1080x2400 竖屏上会把头顶裁掉）。实现方式是通过页面 URL 的
 *   `?hint=` 传给 `assets/live2d/probe.js`，由它在 app.js 之前写 `window.LIVE2D_VIEW_HINT` ——
 *   **不需要额外 reloadModel**，首屏就按目标取景加载（省一次 ~0.7 s 的模型重载）。
 *   运行时切换用 `Live2DController.applyViewHint()`（走 reloadModel，会重载模型）。
 * @param targetFps 渲染帧率上限。**默认 0 = 跟随「设置 / 动画流畅度」**（默认 60fps）。
 *   角色是待机立绘：待机与播放中 60fps 才顺滑（30fps 用户实测"明显卡"）；生成回复期间由
 *   编排层 `setRenderPaused(true)` 完全暂停（保留最后一帧），把 CPU 让给 llama；
 *   非角色页同样暂停。低端机/省电可在设置里降到 45/30fps。
 *   首屏通过 URL 的 `?fps=` 生效，运行时用 `Live2DController.setTargetFps()` 切换。
 * @param scene 非 null = 多引擎场景外观（PMX / glTF / GLB / Spine 卡）：页面换成
 *   `assets/character/pmx.html` 或 `scene.html`，资源走 `https://livetts.card/<id>/...`
 *   虚拟域（`__images__` 返回卡内图片清单）；此时不探 `window.__probe`、不做 Live2D 口型自检。
 *   null = 原 Live2D 页面（卡内/外置模型由 [AvatarLoader] 经 `reloadModel*` 加载）。
 */
@Composable
fun Live2DView(
    modifier: Modifier = Modifier,
    hint: String = "full",
    targetFps: Int = 0,
    scene: com.livetts.android.core.CardStore.Card? = null,
    onController: (Live2DController) -> Unit = {},
    onPhase: (Live2DPhase, String) -> Unit = { _, _ -> },
    onTapZone: (String) -> Unit = {},
    onLongPressZone: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val normalizedHint = if (hint == "bust") "bust" else "full"
    // 角色卡（A12 Phase 2）：卡目录在 filesDir/cards/<id>/，卡内 model3.json 通过
    // 虚拟域 https://livetts.card/<id>/<相对路径> 交给下面的 shouldInterceptRequest 读盘。
    // 不需要 INTERNET 权限：这是 WebView 内部请求拦截，不发网络。
    val cardRoot = remember { java.io.File(context.filesDir, "cards") }
    // 外置 Live2D 模型库根（getExternalFilesDir(null)/live2d，回落 filesDir/live2d）。
    // 外置模型经虚拟域 https://livetts.live2d/<modelId>/<相对路径> 交给拦截器读盘，不发网络。
    val live2dLibraryRoot = remember { AvatarLibrary.root(context) }
    // targetFps <= 0 表示跟随「设置 / 动画流畅度」（默认 60fps）
    val settingsFps by Live2DRenderSettings.fpsState
    val fps = (if (targetFps > 0) targetFps else settingsFps).coerceIn(1, 120)
    val pageUrl = if (scene == null) {
        "$PAGE_URL?hint=$normalizedHint&fps=$fps"
    } else {
        // PMX 卡走 pmx.html（内含同一份引擎宿主），其余场景（gltf/glb/spine）走 scene.html。
        val page = if (scene.avatarType == "pmx") "pmx" else "scene"
        "file:///android_asset/character/$page.html?card=${scene.id}&fps=$fps"
    }
    val lifecycleOwner = context as? LifecycleOwner
    val main = remember { Handler(Looper.getMainLooper()) }
    val phase = remember { mutableStateOf(Live2DPhase.INIT) }
    val hint = remember { mutableStateOf("正在准备 WebView…") }
    val webRef = remember { mutableStateOf<WebView?>(null) }
    val controllerRef = remember { mutableStateOf<Live2DController?>(null) }
    val destroyed = remember { AtomicBoolean(false) }
    val timing = remember { LoadTiming() }

    val onControllerLatest = rememberUpdatedState(onController)
    val onPhaseLatest = rememberUpdatedState(onPhase)
    val onTapLatest = rememberUpdatedState(onTapZone)
    val onLongLatest = rememberUpdatedState(onLongPressZone)

    // 从设置读回用户选择（默认 60fps），并在设置变化时对正在跑的 WebView 立刻生效
    LaunchedEffect(Unit) { Live2DRenderSettings.load(context) }
    LaunchedEffect(fps) { controllerRef.value?.setTargetFps(fps) }

    fun setPhase(next: Live2DPhase, text: String) {
        if (destroyed.get()) return
        phase.value = next
        hint.value = text
        Log.i(Live2DController.TAG, "phase=$next · $text")
        onPhaseLatest.value(next, text)
    }

    fun retry() {
        val web = webRef.value ?: return
        if (destroyed.get()) return
        timing.startedAt = SystemClock.elapsedRealtime()
        setPhase(Live2DPhase.LOADING, "重新加载模型资产…")
        runCatching { web.reload() }
    }

    fun destroyOnce(web: WebView?) {
        if (web == null) return
        if (!destroyed.compareAndSet(false, true)) return
        controllerRef.value?.detach()
        main.removeCallbacksAndMessages(null)
        runCatching {
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.loadUrl("about:blank")
            web.clearHistory()
            web.removeAllViews()
            web.destroy()
        }
        webRef.value = null
        controllerRef.value = null
        Log.i(Live2DController.TAG, "WebView destroyed")
    }

    // 就绪超时兜底：不要无限停在 loading（LIVE2D_BRIDGE.md §7.5）
    DisposableEffect(phase.value) {
        val watchdog = Runnable {
            if (phase.value != Live2DPhase.READY && phase.value != Live2DPhase.ERROR) {
                Log.w(Live2DController.TAG, "TIMEOUT: 30s 未收到 vitsHost.onReady()")
                setPhase(
                    Live2DPhase.ERROR,
                    "30 秒仍未就绪：模型资产没加载出来？\nlogcat 过滤 LivettsLive2D 看原因",
                )
            }
        }
        if (phase.value == Live2DPhase.LOADING || phase.value == Live2DPhase.INIT) {
            main.postDelayed(watchdog, 30_000)
        }
        onDispose { main.removeCallbacks(watchdog) }
    }

    // WebView 生命周期
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            val web = webRef.value ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> web.onPause()
                Lifecycle.Event.ON_RESUME -> web.onResume()
                Lifecycle.Event.ON_DESTROY -> destroyOnce(web)
                else -> Unit
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            destroyOnce(webRef.value)
        }
    }

    // 调试通道（仅 debuggable）：用 adb broadcast 远程暂停/恢复渲染、改帧率。
    // 为什么需要：端到端压测要对比「120fps / 30fps / 完全暂停」三档对 decode 与 TTS 的影响，
    // 而暂停开关还没接进编排层（A12 之后会接「生成期间自动暂停」）。
    //   adb shell am broadcast -a com.livetts.android.DEBUG_RENDER_PAUSE --ez paused true
    //   adb shell am broadcast -a com.livetts.android.DEBUG_RENDER_FPS --ei fps 30
    DisposableEffect(Unit) {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            return@DisposableEffect onDispose { }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                when (intent?.action) {
                    ACTION_DEBUG_PAUSE -> {
                        val paused = intent.getBooleanExtra("paused", true)
                        controllerRef.value?.setRenderPaused(paused) { r ->
                            Log.i(Live2DController.TAG, "DEBUG setRenderPaused($paused) -> $r")
                        }
                    }
                    ACTION_DEBUG_FPS -> {
                        val n = intent.getIntExtra("fps", 30)
                        controllerRef.value?.setTargetFps(n) { r ->
                            Log.i(Live2DController.TAG, "DEBUG setTargetFps($n) -> $r")
                        }
                    }
                    ACTION_DEBUG_SAY -> {
                        val jp = intent.getStringExtra("jp") ?: ""
                        val zh = intent.getStringExtra("zh") ?: ""
                        controllerRef.value?.say(jp, zh)
                        Log.i(Live2DController.TAG, "DEBUG say jp=${jp.length} zh=${zh.length}")
                        // 300ms 后把气泡的 rect/样式打出来，便于核对与「对话/设置」按钮是否重叠
                        val c = controllerRef.value
                        if (c != null) {
                            main.postDelayed({
                                c.probeInfo { json ->
                                    val i = json.indexOf("\"bubble\":")
                                    if (i >= 0) {
                                        val end = json.indexOf("},", i)
                                        Log.i(
                                            Live2DController.TAG,
                                            "DEBUG bubble-rect " +
                                                json.substring(i, minOf(json.length, if (end > 0) end + 1 else i + 260)),
                                        )
                                    }
                                }
                            }, 300)
                        }
                    }
                    ACTION_DEBUG_BUBBLE -> {
                        val bottom = intent.getFloatExtra("bottom", -1f)
                        if (bottom > 0f) {
                            controllerRef.value?.setBubbleBottom(bottom) { r ->
                                Log.i(Live2DController.TAG, "DEBUG bubbleBottom($bottom) -> $r")
                            }
                        }
                        val width = intent.getIntExtra("width", 0)
                        if (width > 0) {
                            controllerRef.value?.setBubbleWidth(width) { r ->
                                Log.i(Live2DController.TAG, "DEBUG bubbleWidth($width) -> $r")
                            }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_DEBUG_PAUSE)
            addAction(ACTION_DEBUG_FPS)
            addAction(ACTION_DEBUG_SAY)
            addAction(ACTION_DEBUG_BUBBLE)
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
        }.isSuccess
        Log.i(Live2DController.TAG, "debug control receiver registered=$registered")
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    // 轮询兜底：onPageFinished 之后探一次 window.vits，给「onReady 没来」留下证据
    fun pollVits(attempt: Int) {
        val web = webRef.value ?: return
        if (controllerRef.value?.ready == true || attempt > 10) return
        web.evaluateJavascript(
            "(function(){try{return [typeof window.vits, typeof window.__probe," +
                " !!window.PIXI, (window.LIVE2D_MODEL_URL||'').length].join(',');}" +
                "catch(e){return 'err:'+e;}})()",
        ) { report -> Log.i(Live2DController.TAG, "poll#$attempt vits,probe,PIXI,modelUrlLen = $report") }
        main.postDelayed({ pollVits(attempt + 1) }, 1000)
    }

    Box(modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                // 场景页（assets/character/*）自带引擎脚本，不依赖 assets/web（瘦包也能渲染）；
                // 只有 Live2D 页才需要 assets/web/app.js。
                if (scene == null && !hasWebAssets(ctx)) {
                    setPhase(
                        Live2DPhase.ERROR,
                        "APK 里没有 assets/web/。\n" +
                            "这是 A1 的 stageExternalAssets 没打进包（-PlivettsExternalAssets=false 的瘦壳包？）。",
                    )
                    return@AndroidView View(ctx)
                }
                val web = createWebView(ctx)
                webRef.value = web
                val controller = Live2DController(web)
                controllerRef.value = controller
                onControllerLatest.value(controller)

                val bridge = VitsHostBridge(
                    main = main,
                    readyCb = {
                        val elapsedMs =
                            if (timing.startedAt > 0) SystemClock.elapsedRealtime() - timing.startedAt else -1L
                        Log.i(Live2DController.TAG, "READY in ${elapsedMs} ms (JS onReady)")
                        controller.onWebReady(elapsedMs)
                        if (scene != null) {
                            // 场景页没有 Live2D 的 window.__probe（info/drain/self-check 都不适用）。
                            setPhase(Live2DPhase.READY, "场景角色就绪（${scene.avatarType}） ${elapsedMs} ms")
                        } else {
                            setPhase(Live2DPhase.READY, "页面就绪（无模型时等待导入角色卡） ${elapsedMs} ms")
                            main.postDelayed({
                                if (destroyed.get()) return@postDelayed
                                controller.probeInfo { info ->
                                    if (runCatching { org.json.JSONObject(info).optBoolean("modelLoaded") }.getOrDefault(false)) {
                                        // 息屏（屏幕非交互）时 WebView 的 requestAnimationFrame 会被系统暂停，frames 必然为 0，
                                        // 这时自检没有意义 —— 真机息屏冷启时误报过 MOUTH-DRIVER-DEAD（paused=false/tickerRunning=true）。
                                        val interactive = runCatching {
                                            (ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)
                                                ?.isInteractive ?: true
                                        }.getOrDefault(true)
                                        if (interactive) {
                                            runSelfCheck(controller)
                                        } else {
                                            Log.i(Live2DController.TAG, "screen not interactive; skip mouth-driver self-check")
                                        }
                                    } else Log.i(Live2DController.TAG, "normal empty/loading model state; skip model diagnostics")
                                }
                            }, 2_000)
                        }
                    },
                    errorCb = { code ->
                        if (code == "reload-ok") {
                            Log.i(Live2DController.TAG, "ignore legacy onError(reload-ok)")
                        } else {
                            Log.e(Live2DController.TAG, "JS onError($code)")
                            setPhase(Live2DPhase.ERROR, "渲染出错: $code")
                        }
                    },
                    tapCb = { zone ->
                        Log.i(Live2DController.TAG, "TAP zone=$zone")
                        if (!destroyed.get()) onTapLatest.value(zone)
                    },
                    longPressCb = { zone ->
                        Log.i(Live2DController.TAG, "LONG-PRESS zone=$zone")
                        if (!destroyed.get()) onLongLatest.value(zone)
                    },
                )

                web.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        // 每次导航（含 webView.reload()）都重开始计时：首次/二次加载对比靠这个
                        timing.startedAt = SystemClock.elapsedRealtime()
                        Log.i(Live2DController.TAG, "onPageStarted $url")
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        super.onPageFinished(view, url)
                        val ms = if (timing.startedAt > 0) {
                            SystemClock.elapsedRealtime() - timing.startedAt
                        } else {
                            -1L
                        }
                        Log.i(Live2DController.TAG, "onPageFinished ${ms} ms · $url")
                        pollVits(0)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val target = request.url?.toString() ?: return true
                        return !target.startsWith(PAGE_URL) // 只允许页面自身，其它跳转一律拦掉
                    }

                    /**
                     * 角色卡模型虚拟域（A12 Phase 2）。
                     *
                     * URL：`https://livetts.card/<cardId>/<相对卡根目录的路径>`
                     *   - 例：`https://livetts.card/xya/live2d/xya.model3.json`
                     *   - 页面是 `file://`，跨源 XHR 需要 `Access-Control-Allow-Origin: *`。
                     *
                     * 映射到 `filesDir/cards/<cardId>/<相对路径>`。安全：
                     *   - cardId 必须匹配 [CARD_ID_RE]（与 CardStore 的 manifest.id 规则一致）；
                     *   - 路径段不允许 `..`；
                     *   - 解析后的 canonicalPath 必须仍在 `cards/<cardId>/` 之内；
                     *   - 不满足 → 404（打日志，页面侧会报错但不会崩）。
                     *
                     * `.moc3` 必须是 `application/octet-stream`：Cubism Core 要 ArrayBuffer，
                     * 给成 text/plain 或空会解析失败且报错信息极其隐晦。
                     */
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        val url = request.url ?: return null
                        // 外置模型库虚拟域（livetts.live2d）：与卡内虚拟域（livetts.card）分开关闭，
                        // 映射规则/安全校验在纯函数 VirtualLive2D.resolve 里（JVM 单测覆盖）。
                        if (url.scheme == "https" && url.host == VirtualLive2D.HOST) {
                            return serveExternalModel(live2dLibraryRoot, url.pathSegments.orEmpty(), url.toString())
                        }
                        if (url.scheme != "https" || url.host != CARD_HOST) return null
                        val segments = url.pathSegments.orEmpty()
                        if (segments.isEmpty()) {
                            return missing("$url", "empty path")
                        }
                        val cardId = segments[0]
                        if (!CARD_ID_RE.matches(cardId)) {
                            return missing("$url", "bad card id '$cardId'")
                        }
                        val relSegments = segments.drop(1)
                        if (relSegments.isEmpty() || relSegments.any { it.isEmpty() || it == ".." || it == "." }) {
                            return missing("$url", "bad relative path $relSegments")
                        }
                        val cardDir = java.io.File(cardRoot, cardId)
                        val target = java.io.File(cardDir, relSegments.joinToString("/"))
                        val canonicalRoot = runCatching { cardDir.canonicalPath }.getOrNull()
                            ?: return missing("$url", "canonical root failed")
                        val canonicalTarget = runCatching { target.canonicalPath }.getOrNull()
                            ?: return missing("$url", "canonical target failed")
                        if (canonicalTarget != canonicalRoot &&
                            !canonicalTarget.startsWith(canonicalRoot + java.io.File.separator)
                        ) {
                            Log.e(
                                Live2DController.TAG,
                                "CARD 403 path traversal blocked: $url -> $canonicalTarget",
                            )
                            return missing("$url", "path traversal")
                        }
                        // 场景页只能读取 URL 指定的那张卡（防止场景页/恶意脚本跨卡读文件）。
                        if (scene != null && scene.id != cardId) {
                            return missing(url.toString(), "wrong card")
                        }
                        // 场景页的图片清单（贴图）：该卡目录下所有图片的相对路径 JSON 数组。
                        // 返回空数组（而非 404）也是合法结果：纯色 / 无贴图的模型仍可渲染。
                        if (scene != null && relSegments == listOf("__images__")) {
                            val images = cardDir.walkTopDown()
                                .filter { it.isFile && it.extension.lowercase() in SCENE_IMAGE_EXTENSIONS }
                                .map { it.relativeTo(cardDir).invariantSeparatorsPath }
                                .toList()
                            Log.i(
                                Live2DController.TAG,
                                "SCENE images card=$cardId count=${images.size}",
                            )
                            return WebResourceResponse(
                                "application/json",
                                "utf-8",
                                200,
                                "OK",
                                mapOf(
                                    "Access-Control-Allow-Origin" to "*",
                                    "Cache-Control" to "no-store",
                                ),
                                org.json.JSONArray(images).toString().toByteArray(Charsets.UTF_8).inputStream(),
                            )
                        }
                        if (!target.isFile) {
                            return missing("$url", "not found: ${target.absolutePath}")
                        }
                        val mime = mimeFor(target.name)
                        return try {
                            val headers = HashMap<String, String>()
                            headers["Access-Control-Allow-Origin"] = "*"
                            headers["Cache-Control"] = "no-cache"
                            WebResourceResponse(
                                mime,
                                null,
                                200,
                                "OK",
                                headers,
                                java.io.FileInputStream(target),
                            )
                        } catch (t: Throwable) {
                            Log.e(Live2DController.TAG, "CARD read failed: $target", t)
                            missing("$url", "read failed: ${t.message}")
                        }
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        super.onReceivedError(view, request, error)
                        if (!request.isForMainFrame) return
                        val desc = "WebView 主框架加载失败: ${error.errorCode} ${error.description}"
                        Log.e(Live2DController.TAG, desc)
                        setPhase(Live2DPhase.ERROR, desc)
                    }
                }
                web.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                        Log.d(Live2DController.TAG, "JS ${msg.messageLevel()}: ${msg.message()}")
                        return true
                    }
                }

                // ★ addJavascriptInterface 必须在 loadUrl 之前：API 只在「文档开始加载」时注入桥对象
                web.addJavascriptInterface(bridge, "vitsHost")

                timing.startedAt = SystemClock.elapsedRealtime()
                setPhase(
                    Live2DPhase.LOADING,
                    if (scene == null) "正在解析模型资产（model_data.js 约 10 MB）…"
                    else "正在加载场景角色（${scene.avatarType}）…",
                )
                web.loadUrl(pageUrl)
                web
            },
            onRelease = { view -> if (view is WebView) destroyOnce(view) },
        )

        if (phase.value != Live2DPhase.READY) {
            // 盖住 WebView：10 MB 的 model_data.js 同步解析期间浏览器不会绘制页面里的 loading 文案，
            // 所以「别让用户看白屏」必须由原生这层来做。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(ComposeColor(0xFF0E1016), ComposeColor(0xFF141926)),
                        ),
                    ),
            ) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (phase.value == Live2DPhase.ERROR) {
                        Text(
                            text = hint.value,
                            color = ComposeColor(0xFFFF8A8A),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 28.dp),
                        )
                        TextButton(onClick = { retry() }) {
                            Text("重试", color = ComposeColor(0xFF5FD3A0))
                        }
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(34.dp),
                            color = ComposeColor(0xFF5FD3A0),
                            strokeWidth = 3.dp,
                        )
                        Text(
                            text = hint.value,
                            color = ComposeColor(0xFFC3CAD6),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 28.dp),
                        )
                        Text(
                            text = "10 MB 内联模型首次加载约 2-3 秒",
                            color = ComposeColor(0xFF6B7484),
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 就绪 2 秒后自检一次：`window.__probe.info().frames` 必须大于 0 —— 这才是
 * 「beforeModelUpdate 驱动真的挂上了」的直接证据。为 0 说明拿到的是旧 asset（无口型）。
 */
private fun runSelfCheck(controller: Live2DController) {
    controller.probeInfo { json ->
        Log.i(Live2DController.TAG, "PROBE $json")
        try {
            val o = JSONObject(json)
            val frames = o.optInt("frames", -1)
            // 非角色页（设置/对话/提醒）渲染本来就是暂停的（paused=true, tickerRunning=false）：
            // 这时 frames=0 是正常的，不能据此判"口型驱动没挂上"（真机在设置页切卡时误报过）。
            if (o.optBoolean("paused", false)) {
                Log.i(Live2DController.TAG, "PROBE paused，跳过口型驱动自检（frames=$frames）")
                return@probeInfo
            }
            if (frames <= 0) {
                Log.e(
                    Live2DController.TAG,
                    "MOUTH-DRIVER-DEAD: beforeModelUpdate 从未触发（frames=0）——" +
                        "拿到的可能是 686 行旧版 app.js，口型/表情不会动",
                )
            } else {
                Log.i(Live2DController.TAG, "MOUTH-DRIVER-OK: frames=$frames，口型/表情每帧在写参数")
            }
        } catch (e: Exception) {
            Log.w(Live2DController.TAG, "probe info 解析失败: ${e.message}")
        }
    }
}

/** 单次加载的计时（只在主线程读写）。 */
internal class LoadTiming {
    @Volatile
    var startedAt: Long = 0L
}

private const val PAGE_URL = "file:///android_asset/live2d/index.html"

/** 调试广播：暂停/恢复渲染（仅 debuggable 构建注册，供 adb 压测用）。 */
const val ACTION_DEBUG_PAUSE = "com.livetts.android.DEBUG_RENDER_PAUSE"

/** 调试广播：改渲染帧率上限（仅 debuggable 构建注册）。 */
const val ACTION_DEBUG_FPS = "com.livetts.android.DEBUG_RENDER_FPS"

/** 调试广播：显示一句双语气泡（`--es jp ... --es zh ...`，仅 debuggable 构建注册）。 */
const val ACTION_DEBUG_SAY = "com.livetts.android.DEBUG_SAY"

/** 调试广播：气泡位置（`--ef bottom 17.5 --ei width 64`，仅 debuggable 构建注册）。 */
const val ACTION_DEBUG_BUBBLE = "com.livetts.android.DEBUG_BUBBLE"

/** 与资产 style.css / Compose 背景一致的底色（WebView 不能透明，见 createWebView 注释）。 */
private const val WEB_BACKGROUND = 0xFF0E1016.toInt()

private fun hasWebAssets(context: Context): Boolean = try {
    context.assets.open("web/app.js").use { it.read() > 0 }
} catch (e: Exception) {
    Log.e(Live2DController.TAG, "assets/web/app.js 缺失: ${e.javaClass.simpleName}")
    false
}

@SuppressLint("SetJavaScriptEnabled")
private fun createWebView(context: Context): WebView {
    val web = WebView(context)
    // 这里**必须**给不透明底色（与资产 style.css / App 背景同一个 #0E1016）：
    // WebView 设成透明时，实测（真机 Adreno + 模拟器 SwiftShader 均复现）
    // DOM（气泡）能正常合成，但 WebGL canvas 层完全不可见 —— 模型"黑屏"，
    // 而 renderer.extract 采样到 23 万个不透明像素（说明 Cubism 画了）。
    // 详见 docs/live2d/WEBVIEW_BRIDGE.md §5。
    web.setBackgroundColor(WEB_BACKGROUND)
    web.overScrollMode = View.OVER_SCROLL_NEVER
    web.isHorizontalScrollBarEnabled = false
    web.isVerticalScrollBarEnabled = false
    web.isLongClickable = false

    val s = web.settings
    s.javaScriptEnabled = true
    s.domStorageEnabled = true
    // API 30+ 默认 allowFileAccess=false；file:// 页面必须显式开
    s.allowFileAccess = true
    s.allowContentAccess = true
    @Suppress("DEPRECATION")
    s.allowFileAccessFromFileURLs = true
    @Suppress("DEPRECATION")
    s.allowUniversalAccessFromFileURLs = true
    s.mediaPlaybackRequiresUserGesture = false
    s.useWideViewPort = false
    s.loadWithOverviewMode = false
    s.setSupportZoom(false)
    s.builtInZoomControls = false
    s.displayZoomControls = false
    s.cacheMode = WebSettings.LOAD_NO_CACHE

    val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    if (debuggable) {
        @Suppress("DEPRECATION")
        WebView.setWebContentsDebuggingEnabled(true) // chrome://inspect
    }
    return web
}

/**
 * JS → Kotlin 的 4 个入口（docs/assets/LIVE2D_BRIDGE.md §3，名字一个都不能改）：
 * onReady / onError(code) / onTap(zone) / onLongPress(zone)。
 *
 * 方法在 JavaBridge 线程（不是主线程）执行，所以一律 post 回主线程再动状态。
 * 页面在 `vitsHost` 缺席时是静默忽略的 —— 所以每个回调都先打一行日志，
 * 「点了没反应」时先看这行日志有没有出现。
 */
private class VitsHostBridge(
    private val main: Handler,
    private val readyCb: () -> Unit,
    private val errorCb: (String) -> Unit,
    private val tapCb: (String) -> Unit,
    private val longPressCb: (String) -> Unit,
) {
    @JavascriptInterface
    fun onReady() {
        Log.i(Live2DController.TAG, "vitsHost.onReady() [JavaBridge]")
        main.post { readyCb() }
    }

    @JavascriptInterface
    fun onError(code: String?) {
        val c = code ?: ""
        Log.e(Live2DController.TAG, "vitsHost.onError($c) [JavaBridge]")
        main.post { errorCb(c) }
    }

    @JavascriptInterface
    fun onTap(zone: String?) {
        val z = zone ?: "body"
        Log.i(Live2DController.TAG, "vitsHost.onTap($z) [JavaBridge]")
        main.post { tapCb(z) }
    }

    @JavascriptInterface
    fun onLongPress(zone: String?) {
        val z = zone ?: "body"
        Log.i(Live2DController.TAG, "vitsHost.onLongPress($z) [JavaBridge]")
        main.post { longPressCb(z) }
    }
}

// ---------------------------------------------------------------------------
// 角色卡虚拟域（A12 Phase 2）—— 只给 shouldInterceptRequest 用
// ---------------------------------------------------------------------------

/** 卡内模型资源的虚拟域。页面是 file://，跨源 XHR 靠拦截器响应头放行，不发网络。 */
private const val CARD_HOST = "livetts.card"

/** 与 CardStore 的 manifest.id 规则一致（它同时是目录名，绝不能含路径分隔符）。 */
private val CARD_ID_RE = Regex("^[a-z0-9_-]{1,32}$")

/** 场景页 `__images__` 清单收录的图片扩展名（小写；Cubism 的 `.moc3` 与模型 JSON 不算）。 */
private val SCENE_IMAGE_EXTENSIONS = setOf("png", "jpeg", "jpg", "webp", "bmp")

/**
 * MIME 映射。**`.moc3` 必须是 application/octet-stream**（Cubism Core 要 ArrayBuffer，
 * 给 text/plain 或空会解析失败且报错极其隐晦）。动作文件 `motions/hk416.json` 没有
 * `.motion3` 后缀，所以 `.json` 一律按 application/json 给，别按扩展名过滤。
 */
private fun mimeFor(name: String): String {
    val lower = name.lowercase()
    return when {
        lower.endsWith(".moc3") -> "application/octet-stream"
        lower.endsWith(".json") -> "application/json"
        lower.endsWith(".png") -> "image/png"
        lower.endsWith(".webp") -> "image/webp"
        lower.endsWith(".wav") -> "audio/wav"
        lower.endsWith(".mp3") -> "audio/mpeg"
        else -> "application/octet-stream"
    }
}

/** 404 响应 + 一行日志（页面侧会报错，但不会崩；日志里能看到到底是哪个 URL/路径）。 */
private fun missing(url: String, why: String): WebResourceResponse {
    Log.w(Live2DController.TAG, "CARD 404 $url ($why)")
    val headers = HashMap<String, String>()
    headers["Access-Control-Allow-Origin"] = "*"
    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers, null)
}

/**
 * 外置模型虚拟域 `https://livetts.live2d/<modelId>/<相对路径>` 的响应构造。
 * 路径解析/防穿越在 [VirtualLive2D.resolve]；这里只负责：拒绝→404 日志、文件不存在→404、
 * 给 Cubism 所需的 MIME（`.moc3`=application/octet-stream）、ACAO `*`、`Cache-Control: no-cache`。
 */
private fun serveExternalModel(
    root: java.io.File,
    segments: List<String>,
    url: String,
): WebResourceResponse {
    when (val resolved = VirtualLive2D.resolve(root, segments)) {
        is VirtualLive2D.Resolved.Rejected -> {
            val msg = "external 404 $url (${resolved.reason})"
            if (resolved.reason.contains("traversal") || resolved.reason.contains("escapes")) {
                AvatarLog.e(msg)
            } else {
                AvatarLog.w(msg)
            }
            return missingExternal()
        }
        is VirtualLive2D.Resolved.Allowed -> {
            val target = resolved.target
            if (!target.isFile) {
                AvatarLog.w("external 404 $url (not found: ${target.absolutePath})")
                return missingExternal()
            }
            return try {
                val headers = HashMap<String, String>()
                headers["Access-Control-Allow-Origin"] = "*"
                headers["Cache-Control"] = "no-cache"
                WebResourceResponse(
                    mimeFor(target.name),
                    null,
                    200,
                    "OK",
                    headers,
                    java.io.FileInputStream(target),
                )
            } catch (t: Throwable) {
                AvatarLog.e("external read failed: $target", t)
                missingExternal()
            }
        }
    }
}

private fun missingExternal(): WebResourceResponse {
    val headers = HashMap<String, String>()
    headers["Access-Control-Allow-Origin"] = "*"
    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers, null)
}
