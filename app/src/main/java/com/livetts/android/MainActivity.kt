package com.livetts.android

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.nativellama.LlamaNative
import com.livetts.android.reminder.ReminderScreen
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.tts.TtsDeviceSelfTest

/**
 * P1 shell screen: proves that the Compose app starts and that the NDK-built
 * `libllama_jni.so` loads and answers. No inference happens here.
 *
 * A7: plus one button that runs the staged TTS acceptance steps on the device
 * (docs/tts/kotlin/INTEGRATION.md section 3) and shows every result inline, so
 * the operator-coverage / numeric / non-silent-audio gates are observable
 * without a debugger.
 */
class MainActivity : ComponentActivity() {

    /** 提醒页是否可见。用 Compose 状态，这样点通知进来的 onNewIntent 也能直接切页 */
    private val showReminder = mutableStateOf(false)

    /** TTS 自检的输出行；由后台线程追加，主线程重组 */
    private val selfTestLines = mutableStateOf<List<String>>(emptyList())
    private val selfTestRunning = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleReminderIntent(intent)
        val report = probeBackend()
        report.forEach { Log.i(TAG, it) }
        setContent {
            MaterialTheme {
                if (showReminder.value) {
                    ReminderScreen(onBack = { showReminder.value = false })
                } else {
                    ShellScreen(
                        report = report,
                        onOpenReminder = { showReminder.value = true },
                        selfTestLines = selfTestLines.value,
                        selfTestRunning = selfTestRunning.value,
                        onRunSelfTest = { runTtsSelfTest() },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleReminderIntent(intent)
    }

    /**
     * 点通知进来时读槽位 key（INTEGRATION.md S7）。
     * key 的取值是 "morning"/"evening"/"custom"；from_reminder=true 表示
     * "用户是点了提醒通知进来的"。这里只做两件事：记一行日志、打开提醒页。
     * TODO(a1): 把这两个值接到页面状态里（提醒页定位到对应槽位 / 首页用语音念出定稿台词）。
     */
    private fun handleReminderIntent(intent: Intent?) {
        val key = intent?.getStringExtra(ReminderScheduler.EXTRA_SLOT_KEY) ?: return
        val fromReminder = intent.getBooleanExtra("livetts.from_reminder", false)
        Log.i("LivettsReminder", "open from reminder: slot=$key fromReminder=$fromReminder")
        showReminder.value = true
    }

    /**
     * TTS 设备自检（A7）：在后台线程按 INTEGRATION.md §3 的顺序跑
     * onnx-only -> g2p -> end-to-end(no audio) -> say(文本)。
     * say() 会阻塞到播放结束，所以不能放在主线程；每一行结果都追加到界面，
     * 同时由 TtsDeviceSelfTest 写进 logcat（TAG=LivettsTts）。
     * 产物：filesDir/tts-selftest.wav（noise_scale=0 基线）与 tts-say.wav（实际播放）。
     */
    private fun runTtsSelfTest() {
        if (selfTestRunning.value) return
        selfTestRunning.value = true
        selfTestLines.value = emptyList()
        Thread({
            var ok = false
            try {
                ok = TtsDeviceSelfTest.run(this) { line ->
                    runOnUiThread { selfTestLines.value = selfTestLines.value + line }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "TTS self-test crashed", t)
                runOnUiThread {
                    selfTestLines.value = selfTestLines.value +
                        "FAIL self-test crashed: ${t.javaClass.simpleName}: ${t.message}"
                }
            } finally {
                val passed = ok
                runOnUiThread {
                    selfTestRunning.value = false
                    if (!passed) {
                        selfTestLines.value = selfTestLines.value + "selftest FAIL (see logcat)"
                    }
                }
            }
        }, "livetts-selftest").start()
    }

    private fun probeBackend(): List<String> {
        val version = runCatching { LlamaNative.version() }
            .getOrElse { unavailable("version", it) }
        val systemInfo = runCatching { LlamaNative.systemInfo() }
            .getOrElse { unavailable("systemInfo", it) }

        return listOf(
            "llama.cpp version = $version",
            "jni library = libllama_jni.so",
            "abi = ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}",
            "device = ${Build.MANUFACTURER} ${Build.MODEL}",
            "android = ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "backend = $systemInfo",
        )
    }

    private fun unavailable(what: String, error: Throwable): String {
        Log.e(TAG, "native $what failed", error)
        return "UNAVAILABLE (${error.javaClass.simpleName}: ${error.message})"
    }

    private companion object {
        const val TAG = "LivettsShell"
    }
}

@Composable
private fun ShellScreen(
    report: List<String>,
    onOpenReminder: () -> Unit,
    selfTestLines: List<String>,
    selfTestRunning: Boolean,
    onRunSelfTest: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "liveTTS Android",
                style = MaterialTheme.typography.headlineMedium,
                fontSize = 30.sp,
            )
            Button(onClick = onOpenReminder) { Text("提醒设置") }
            Button(onClick = onRunSelfTest, enabled = !selfTestRunning) {
                Text(if (selfTestRunning) "TTS 自检中…" else "跑 TTS 设备自检（出声）")
            }
            Text(
                text = report.firstOrNull().orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                fontFamily = FontFamily.Monospace,
                fontSize = 19.sp,
            )
            report.drop(1).forEach { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                )
            }
            if (selfTestLines.isNotEmpty()) {
                Text(
                    text = "TTS 自检",
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 18.sp,
                )
                selfTestLines.forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
