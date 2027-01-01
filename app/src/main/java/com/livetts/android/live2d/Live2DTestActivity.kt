package com.livetts.android.live2d

import com.livetts.android.ui.LivettsPalette

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.ui.LivettsTheme
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.sin

/**
 * Live2D 专用自测页（只在 debug 手测用，不参与正式流程）。
 *
 * 启动方式：
 *   adb -s <device-serial> shell am start -n com.livetts.android/.live2d.Live2DTestActivity
 *   adb -s <device-serial> shell am start -n com.livetts.android/.live2d.Live2DTestActivity \
 *       --es scenario mouth --es hint full --es fps 30
 *
 * hint 取值：full（默认，整幅立绘完整可见）/ bust（半身特写，1080x2400 竖屏上会裁掉头顶）。
 * bubble 取值：气泡下沿占视口高度的百分比（默认 17.5，即模型头顶 17.7% 的正上方）。
 * fps  取值：渲染帧率上限，默认 30（1..120）。120 只用于压测对比，待机立绘不需要。
 * scenario 取值：
 *   mouth      口型阶梯 0/0.2/0.45/0.7/1/0，取 ParamMouthOpenY 轨迹
 *   lip        一次性推 100 格正弦包络，由网页自驱口型
 *   mood       setMood("shy") 后 400ms / 4000ms 读参数
 *   say        双语气泡 + 读 window.__probe 的调用计数
 *   diag       读一次探针汇总
 *   reload     测首次与二次（webView.reload()）加载耗时
 *   pause      暂停渲染 -> 3s 后读 frames -> 恢复 -> 再读（渲染节流取证）
 *   bubble     气泡位置对比：--es bubble 20.5|17.5（下沿百分比），--ez long true 长文本
 *   shot       藏掉面板、显示一句双语气泡（截图用）
 *   all        mouth -> mood -> lip 串起来跑
 *   dom / snap / capture / webglprobe / canvasbg
 *              黑屏排查用（DOM 状态 / 渲染快照 / WebView 自抓 / 最小 WebGL 画布 / canvas 底色）
 *
 * 结果同时打 logcat 与写 filesDir/live2d-test.log（logcat 在共用真机上会被别的 agent 清掉）：
 *   adb logcat -s LivettsLive2D
 *   adb exec-out run-as com.livetts.android cat files/live2d-test.log
 *
 * 页面/桥/生命周期都在 [Live2DView] 里，本类只负责「按按钮 -> 调门面 -> 打日志」。
 */
class Live2DTestActivity : ComponentActivity() {

    private val phase = mutableStateOf(Live2DPhase.INIT)
    private val status = mutableStateOf("启动中…")
    private val lines = mutableStateOf<List<String>>(emptyList())
    private val chromeVisible = mutableStateOf(true)

    private var controller: Live2DController? = null
    private var pendingScenario: String? = null
    private var readySeen = 0
    private var viewHint = "full"
    private var targetFps = 30
    private var renderPaused = false
    private var bubbleBottom = "17.5"
    private var useLongText = false
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingScenario = intent?.getStringExtra(EXTRA_SCENARIO)?.takeIf { it.isNotBlank() }
        viewHint = if (intent?.getStringExtra(EXTRA_HINT) == "bust") "bust" else "full"
        // 同时接受 --ei fps 30（int）和 --es fps 30（string）；不传 = 0 = 跟随设置（默认 60）
        val fpsInt = intent?.getIntExtra(EXTRA_FPS, 0) ?: 0
        val fpsText = intent?.getStringExtra(EXTRA_FPS)?.trim()?.toIntOrNull() ?: 0
        val fpsRaw = if (fpsInt > 0) fpsInt else if (fpsText > 0) fpsText else 0
        targetFps = if (fpsRaw in 15..120) fpsRaw else 0
        bubbleBottom = intent?.getStringExtra(EXTRA_BUBBLE)?.trim()?.takeIf { it.isNotEmpty() } ?: "17.5"
        useLongText = intent?.getBooleanExtra(EXTRA_LONG, false) == true
        log("=== Live2DTestActivity onCreate, scenario=${pendingScenario ?: "-"} hint=$viewHint fps=$targetFps bubbleBottom=$bubbleBottom long=$useLongText ===")
        setContent {
            LivettsTheme {
                Screen()
            }
        }
    }

    override fun onDestroy() {
        controller?.detach()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Composable
    private fun Screen() {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0E1016)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                Live2DView(
                    modifier = Modifier.fillMaxSize(),
                    hint = viewHint,
                    targetFps = targetFps,
                    onController = { c ->
                        controller = c
                        log("controller ready (queued until onReady)")
                    },
                    onPhase = { p, text ->
                        phase.value = p
                        status.value = text
                        if (p == Live2DPhase.READY) {
                            readySeen += 1
                            log("READY#$readySeen ${controller?.lastReadyMs ?: -1}ms")
                            val s = pendingScenario
                            if (s != null && readySeen == 1) {
                                pendingScenario = null
                                runScenario(s)
                            }
                        }
                    },
                    onTapZone = { zone -> log("TAP zone=$zone  (轻点=台词库)") },
                    onLongPressZone = { zone -> log("LONG-PRESS zone=$zone  (长按=LLM)") },
                )
            }

            if (chromeVisible.value) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Color(0xB30E1016))
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "Live2D 自测 · ${phase.value}",
                        color = LivettsPalette.primary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = status.value,
                        color = LivettsPalette.textSecondary,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = "readyCount=${controller?.readyCount ?: 0} readyMs=${controller?.lastReadyMs ?: -1}",
                        color = LivettsPalette.textFaint,
                        fontSize = 10.sp,
                    )
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0xD90E1016))
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Btn("说一句") { controller?.say(JP_LINE, ZH_LINE) }
                        Btn("口型扫描") { controller?.let { mouthSweep(it) } }
                        Btn("包络口型") { controller?.let { lipSweep(it) } }
                        Btn("shy") { controller?.setMood("shy") }
                        Btn("happy") { controller?.setMood("happy") }
                        Btn("动作") { controller?.playMotion("TapHead") }
                        Btn("探针") { controller?.let { dumpInfo(it, "manual") } }
                        Btn("快照") { controller?.snapshot { json -> log("SNAPSHOT $json") } }
                        Btn("取景") {
                            val next = if (viewHint == "full") "bust" else "full"
                            viewHint = next
                            controller?.applyViewHint(next) { ok ->
                                log("VIEW-HINT -> $next result=$ok")
                            }
                        }
                        Btn(if (renderPaused) "恢复" else "暂停") {
                            renderPaused = !renderPaused
                            controller?.setRenderPaused(renderPaused) { r ->
                                log("RENDER-PAUSED=$renderPaused -> $r")
                            }
                        }
                        Btn("重载") { controller?.reloadPage() }
                        Btn("面板") { chromeVisible.value = !chromeVisible.value }
                    }
                    lines.value.forEach { line ->
                        Text(
                            text = line,
                            color = LivettsPalette.textFaint,
                            fontSize = 9.sp,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun Btn(label: String, onClick: () -> Unit) {
        TextButton(onClick = onClick) {
            Text(label, fontSize = 12.sp, color = LivettsPalette.primary)
        }
    }

    // ------------------------------------------------------------------
    // 脚本场景（am start --es scenario xxx）
    // ------------------------------------------------------------------

    private fun runScenario(name: String) {
        val c = controller
        if (c == null) {
            log("SCENARIO $name: no controller")
            return
        }
        log("SCENARIO $name start")
        when (name) {
            "diag" -> dumpInfo(c, "diag")
            "webglprobe" -> {
                // 在页面里叠一个独立的 WebGL canvas（绿色铺满 240x240），验证
                // 「WebGL canvas 能不能被 WebView 合成到屏幕上」——与 Live2D 无关的最小实验
                c.evalRaw(
                    "(function(){var c=document.createElement('canvas');" +
                        "c.style.cssText='position:fixed;left:0;top:0;width:240px;height:240px;z-index:99999;';" +
                        "document.body.appendChild(c);var gl=c.getContext('webgl');" +
                        "if(!gl){return 'no-gl';}" +
                        "function f(){gl.clearColor(0,1,0,1);gl.clear(gl.COLOR_BUFFER_BIT);requestAnimationFrame(f);}f();" +
                        "return 'ok '+c.width+'x'+c.height;})()",
                ) { r -> log("WEBGL-PROBE $r") }
            }
            "canvasbg" -> {
                // 给 Live2D 的 canvas 元素本身铺一个品红底色：验证 canvas 元素是否被布局/绘制
                c.evalRaw(
                    "(function(){var c=document.getElementById('stage');if(!c){return 'no-stage';}" +
                        "c.style.background='#ff00ff';return c.clientWidth+'x'+c.clientHeight;})()",
                ) { r -> log("CANVAS-BG $r") }
            }
            "dom" -> c.evalRaw("(window.__probe ? window.__probe.dom() : null)") { r -> log("DOM $r") }
            "domfix" -> c.evalRaw("(window.__probe ? window.__probe.domfix() : null)") { r -> log("DOMFIX $r") }
            "capture" -> {                // App 内自抓：绕开 screencap/系统合成器，看 WebView 自己 draw 出来的是什么
                chromeVisible.value = false
                c.say(JP_LINE, ZH_LINE)
                after(1000) {
                    c.captureWebViewPng(java.io.File(filesDir, "live2d-selftest.png")) { r ->
                        log("CAPTURE $r")
                    }
                }
            }
            "pause" -> {
                // 渲染节流取证：暂停前后各读一次 frames，外部按时间差算 fps
                dumpInfo(c, "before-pause")
                after(500) {
                    c.setRenderPaused(true) { r -> log("PAUSE -> $r") }
                }
                after(2_500) { dumpInfo(c, "paused-early") }
                after(6_000) { dumpInfo(c, "paused") }
                after(6_500) {
                    c.setRenderPaused(false) { r -> log("RESUME -> $r") }
                }
                after(8_500) { dumpInfo(c, "resumed") }
            }
            "snap" -> after(800) {
                c.snapshot { json -> log("SNAPSHOT $json") }
                dumpInfo(c, "snap")
            }
            "mouth" -> mouthSweep(c)
            "lip" -> lipSweep(c)
            "mood" -> moodSweep(c, "shy")
            "say" -> {
                c.say(JP_LINE, ZH_LINE)
                after(500) { dumpInfo(c, "after-say") }
            }
            "reload" -> {
                log("first load ready in ${c.lastReadyMs} ms")
                after(1500) {
                    log("triggering webView.reload() for second load measurement")
                    c.reloadPage()
                }
            }
            "shot" -> {
                // 截图用：藏掉面板，让模型占满屏；同时显示一句双语气泡证明 sayBi 通路
                chromeVisible.value = false
                c.say(JP_LINE, ZH_LINE)
                log("SHOT: chrome hidden, bubble shown")
            }
            "bubble" -> {
                // 气泡下沿位置候选：--es bubble 20.5|17.5，--ez long true 用长文本
                chromeVisible.value = false
                val pct = bubbleBottom.toFloatOrNull() ?: 17.5f
                c.setBubbleBottom(pct) { r -> log("BUBBLE-BOTTOM $pct -> $r") }
                if (useLongText) {
                    c.say(LONG_JP, LONG_ZH)
                    log("BUBBLE: long text (zh=${LONG_ZH.length} chars)")
                } else {
                    c.say(JP_LINE, ZH_LINE)
                    log("BUBBLE: normal text bottom=${pct}%")
                }
                after(600) { dumpInfo(c, "bubble") }
            }
            "all" -> {
                mouthSweep(c)
                after(3500) { moodSweep(c, "shy") }
                after(9000) { lipSweep(c) }
            }
            else -> log("unknown scenario '$name'")
        }
    }

    /** 口型阶梯：0 -> 0.2 -> 0.45 -> 0.7 -> 1 -> 0，每档 350 ms，然后取走参数轨迹。 */
    private fun mouthSweep(c: Live2DController) {
        val values = listOf(0.0f, 0.2f, 0.45f, 0.7f, 1.0f, 0.0f)
        values.forEachIndexed { i, v ->
            after(i * 350L) {
                c.setMouth(v)
                log("setMouth($v)")
            }
        }
        after(values.size * 350L + 200L) { c.drainLipTrace { json -> logTrace("mouth-sweep", json) } }
    }

    /** 包络自驱：一次性推 100 格正弦包络（20 ms/格），网页按 elapsed 自己取，桥只调 1 次。 */
    private fun lipSweep(c: Live2DController) {
        val env = FloatArray(100) { i -> (0.5 + 0.5 * sin(i / 7.0 * PI)).toFloat() }
        c.startLipSync(env, 20)
        log("startLipSync(env=100, step=20ms)")
        after(1200) { c.drainLipTrace { json -> logTrace("envelope", json) } }
    }

    /** 表情：400 ms 后读参数（表情还在），4 s 后再读（180 帧衰减应已回落）。 */
    private fun moodSweep(c: Live2DController, mood: String) {
        c.setMood(mood)
        log("setMood($mood)")
        after(400) { dumpInfo(c, "mood+400ms") }
        after(4000) { dumpInfo(c, "mood+4000ms") }
    }

    private fun dumpInfo(c: Live2DController, tag: String) {
        c.probeInfo { json -> log("INFO[$tag] $json") }
    }

    private fun logTrace(tag: String, json: String) {
        try {
            val o = JSONObject(json)
            val arr = o.optJSONArray("trace")
            val lip = o.optJSONObject("lip")
            val n = arr?.length() ?: 0
            val sb = StringBuilder()
            for (i in 0 until minOf(n, 40)) {
                val e = arr?.getJSONObject(i) ?: continue
                sb.append(e.optInt("t")).append('=').append(e.optDouble("v")).append(' ')
            }
            log("TRACE[$tag] n=$n lip=$lip vals=$sb")
        } catch (e: Exception) {
            log("TRACE[$tag] parse fail: ${e.message}")
        }
    }

    private fun after(ms: Long, block: () -> Unit) {
        main.postDelayed(Runnable { block() }, ms)
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        appendToFile(msg)
        val line = if (msg.length > 240) msg.substring(0, 240) + "..." else msg
        lines.value = (lines.value + line).takeLast(6)
    }

    /**
     * 同时落一份文件：本机是多个 agent 共用的真机，logcat 随时会被别人 `-c` 清掉
     * （实测过），自测证据写到应用私有目录最稳，取的时候用
     *   adb shell run-as com.livetts.android cat files/live2d-test.log
     */
    private fun appendToFile(msg: String) {
        try {
            java.io.File(filesDir, LOG_FILE).appendText(
                java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) +
                    " " + msg + "\n",
                Charsets.UTF_8,
            )
        } catch (e: Exception) {
            // 写文件失败不影响自测
        }
    }

    companion object {
        const val EXTRA_SCENARIO = "scenario"
        const val EXTRA_HINT = "hint"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BUBBLE = "bubble"
        const val EXTRA_LONG = "long"
        const val TAG = "LivettsLive2D"
        const val LOG_FILE = "live2d-test.log"

        private const val JP_LINE = "おかえりなさい、お兄ちゃん。今日もおつかれさま。"
        private const val ZH_LINE = "欢迎回来，哥哥。今天也辛苦了。"
        private const val LONG_JP =
            "おかえりなさい、お兄ちゃん。今日もおつかれさま。外は雨だから、傘は玄関に置いてね。" +
                "風邪ひかないように、早めに休んでね。"
        private const val LONG_ZH =
            "欢迎回来，哥哥。今天也辛苦了。外面下雨了，记得把伞放在门口，别着凉了，早点休息哦。"
    }
}
