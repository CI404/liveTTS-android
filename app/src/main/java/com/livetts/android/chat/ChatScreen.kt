package com.livetts.android.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.nativellama.LlamaNative
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 最小对话页：证明 LLM 推理层真的能加载模型、流式出词并给出性能数字。
 *
 * 这一页刻意只做四件事：
 *  1. 从 `context.getExternalFilesDir(null)/models` 目录里找 .gguf（取最大的那个），
 *     找不到就用人话告诉用户该 push 到哪个路径；
 *  2. 一个按钮加载模型（后台线程，绝不阻塞主线程）；
 *  3. 输入框 + 发送，逐 token 追加显示（生成线程 + 轮询线程）；
 *  4. 显示 `prefill / decode ms/token / 首字延迟 / RSS` 与上一轮原始输出。
 *
 * 为什么流式用 Kotlin 侧轮询而不是 JNI 回调：见 `native/llama_jni.cpp` 文件头。
 * 一句话版——省掉 AttachCurrentThread + 跨线程异常处理，只共享一个 std::string，
 * 与鸿蒙版 `getPartial()` 轮询同构，是这里最简单可靠的写法。
 *
 * 参数全部来自 docs/assets/PARAMS_INHERIT.md，不在这一层调：n_ctx=2048、
 * n_threads=4、MAX_TOKENS=30、temp/top_k/top_p/repeat 都在 C++ 侧固定。
 */
@Composable
fun ChatScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val main = remember { Handler(Looper.getMainLooper()) }
    val scroll = rememberScrollState()

    // 模型发现：只扫一次（页面重组不重复列目录）
    val pick = remember { ChatModels.discover(context) }

    var loaded by remember { mutableStateOf(false) }
    var loadStatus by remember { mutableStateOf(statusText(pick)) }
    var running by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("おはよう") }
    var streaming by remember { mutableStateOf("") }
    var turns by remember { mutableStateOf<List<ChatTurn>>(emptyList()) }
    var stats by remember { mutableStateOf("") }
    var rssMb by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }

    // 页面退出时收掉可能还在跑的生成（nativeStop 只是翻一个原子标志，安全）
    DisposableEffect(Unit) {
        onDispose {
            if (running) {
                runCatching { LlamaNative.stop() }
            }
        }
    }

    fun loadModel() {
        val found = pick as? ModelPick.Found ?: return
        if (loaded || running) {
            return
        }
        loadStatus = "加载中…（1.2 GB 模型在模拟器上要几十秒）"
        notice = null
        Log.i(TAG, "load model: ${found.file.absolutePath} (${found.sizeMb} MB)")
        Thread({
            val err = try {
                LlamaNative.initModel(found.file.absolutePath)
            } catch (t: Throwable) {
                "JNI 调用异常：${t.javaClass.simpleName}: ${t.message}"
            }
            val info = runCatching { LlamaNative.modelInfo() }.getOrDefault("")
            val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
            Log.i(TAG, "load result: err=${err ?: "none"} info=$info rss=${rss}MB")
            main.post {
                loaded = err == null
                loadStatus = if (err == null) "已加载：$info" else "加载失败：$err"
                rssMb = rss
            }
        }, "llama-load").start()
    }

    fun send() {
        val text = draft.trim()
        if (text.isEmpty() || running) {
            return
        }
        if (!loaded) {
            notice = "模型还没加载好，先点上面的「加载模型」"
            return
        }
        notice = null
        turns = turns + ChatTurn("你", text)
        draft = ""
        streaming = ""
        running = true
        Log.i(TAG, "send: $text")

        // 生成线程：nativeGenerate 是阻塞的，整个 decode 都在这里跑
        val finished = AtomicBoolean(false)
        Thread({
            val err = try {
                LlamaNative.generate(SYSTEM_PROMPT, text + "/no_think", LlamaNative.MAX_TOKENS)
            } catch (t: Throwable) {
                "JNI 调用异常：${t.javaClass.simpleName}: ${t.message}"
            }
            val raw = runCatching { LlamaNative.partial().text }.getOrDefault("")
            val stat = runCatching { LlamaNative.stats() }.getOrDefault("")
            val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
            Log.i(TAG, "generate done: err=${err ?: "none"} raw=<<<$raw>>> stats=$stat")
            main.post {
                turns = turns + ChatTurn("HK416", raw)
                streaming = ""
                stats = stat
                rssMb = rss
                if (err != null) {
                    notice = err
                }
                running = false
                finished.set(true)
            }
        }, "llama-exec").start()

        // 轮询线程：首字敏感期 25 ms，之后 60 ms（与鸿蒙版实测粒度一致）。
        // 拉到的就是"到目前为止的全文"，直接替换 state，不做增量拼接。
        Thread({
            val t0 = System.currentTimeMillis()
            var firstSeen = false
            while (!finished.get()) {
                val p = runCatching { LlamaNative.partial() }.getOrNull()
                val snapshot = p?.text.orEmpty()
                if (snapshot.isNotEmpty()) {
                    firstSeen = true
                }
                val elapsed = System.currentTimeMillis() - t0
                if (snapshot.isNotEmpty()) {
                    main.post { streaming = snapshot }
                }
                if (elapsed % 500 < 80) {
                    val live = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
                    if (live > 0) {
                        main.post { rssMb = live }
                    }
                }
                val interval = if (!firstSeen && elapsed < 1500) 25L else 60L
                try {
                    Thread.sleep(interval)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "llama-poll").start()
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "对话",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = "返回",
                            modifier = Modifier.rotate(180f).size(14.dp),
                        )
                    }
                },
            )
        },
        containerColor = colors.surface,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ---------------- 模型 ----------------
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("本地模型", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    when (pick) {
                        is ModelPick.Found -> {
                            Text(
                                text = "${pick.file.name}  ${pick.sizeMb} MB" +
                                    if (pick.count > 1) "（共 ${pick.count} 个，选最大的）" else "",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariantSummary,
                            )
                            // 实际选中的路径：真机上有多个候选目录时必须能看见选了哪个
                            Text(
                                text = pick.file.absolutePath,
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                        is ModelPick.Missing -> Text(
                            text = pick.hint,
                            fontSize = 12.sp,
                            color = colors.error,
                        )
                    }
                    Text(loadStatus, fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
                    if (pick is ModelPick.Found) {
                        Button(
                            onClick = { loadModel() },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColorsPrimary(),
                        ) {
                            Text(
                                when {
                                    loaded -> "模型已加载"
                                    running -> "生成中…"
                                    else -> "加载模型"
                                }
                            )
                        }
                    }
                }
            }

            // ---------------- 对话记录 ----------------
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (turns.isEmpty() && streaming.isEmpty()) {
                    Text(
                        text = "发一句「おはよう」，模型应回「日本語|||中国語」。",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                turns.forEach { turn ->
                    ChatBubble(turn.role, turn.text, colors.onSurfaceVariantSummary)
                }
                if (streaming.isNotEmpty()) {
                    ChatBubble("HK416（生成中）", streaming, colors.onSurfaceVariantSummary)
                }
                notice?.let {
                    Text(it, fontSize = 12.sp, color = colors.error)
                }
            }

            // ---------------- 输入 ----------------
            Card(insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // 用 foundation 的 BasicTextField 而不是 Miuix 的 TextField：
                    // 后者是 experimental，参数签名跨小版本会变，这里只依赖
                    // 稳定的基础 API，外观仍放在 Miuix Card 里。
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        textStyle = TextStyle(fontSize = 15.sp),
                        cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                    )
                    Button(
                        onClick = {
                            if (running) {
                                LlamaNative.stop()
                            } else {
                                send()
                            }
                        },
                        modifier = Modifier.width(88.dp),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text(if (running) "停止" else "发送")
                    }
                }
            }

            // ---------------- 统计 ----------------
            SmallTitle("性能")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stats.ifEmpty { "还没有生成过（prefill / decode / 首字 / RSS 会出现）" },
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "RSS = $rssMb MB（/proc/self/status VmRSS）",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(role: String, text: String, secondary: androidx.compose.ui.graphics.Color) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(role, fontSize = 11.sp, color = secondary)
        Text(text, fontSize = 14.sp)
        // 双语行：界面额外拆一行方便看，但上面那行始终是原始文本（含 |||）
        val bilingual = splitBilingual(text)
        if (bilingual != null) {
            Text(
                text = "日：${bilingual.first.trim()}\n中：${bilingual.second.trim()}",
                fontSize = 12.sp,
                color = secondary,
            )
        }
    }
}

private fun splitBilingual(raw: String): Pair<String, String>? {
    val i = raw.indexOf("|||")
    if (i <= 0) {
        return null
    }
    return raw.substring(0, i) to raw.substring(i + 3)
}

private data class ChatTurn(val role: String, val text: String)

/** 模型发现结果。 */
private sealed interface ModelPick {
    data class Found(val file: File, val dir: File, val sizeMb: Long, val count: Int) : ModelPick
    data class Missing(val tried: List<String>) : ModelPick {
        /** 人话错误：告诉用户文件该放哪、用哪条命令放。 */
        val hint: String
            get() = buildString {
                append("没找到 .gguf 模型。往下三个位置都试过了：\n")
                tried.forEach { append("- ").append(it).append('\n') }
                append("push 命令（推荐第 1 个位置）：\n")
                append("adb push <本地模型>.gguf /sdcard/Android/data/com.livetts.android/files/models/")
            }
    }
}

private object ChatModels {
    /**
     * 候选目录（每个都试，第一个有 .gguf 的就用）：
     *  1. `context.getExternalFilesDir(null)/models` —— 应用私有外部目录，首选，
     *     也是 `adb push` 的目标；
     *  2. `context.filesDir/models`                  —— 应用内部目录。真机/模拟器上
     *     如果外部目录被 FUSE 藏了文件（见 docs/llm/ANDROID_LLM.md §4），
     *     可以用 `adb push` 到 /data/local/tmp 再 `run-as` 拷进来；
     *  3. `/sdcard/Download/livetts-models`          —— 公共下载目录；
     *  4. `/sdcard/Android/data/com.livetts.android/files/models` —— 第 1 个的绝对
     *     路径写法，兜底 getExternalFilesDir 返回 null 的情况。
     */
    fun candidates(context: Context): List<File> {
        val appExt = context.getExternalFilesDir(null)?.let { File(it, "models") }
        val internal = File(context.filesDir, "models")
        val downloads = File("/sdcard/Download/livetts-models")
        val scoped = File("/sdcard/Android/data/com.livetts.android/files/models")
        return listOfNotNull(appExt, internal, downloads, scoped).distinctBy { it.absolutePath }
    }

    fun discover(context: Context): ModelPick {
        val tried = mutableListOf<String>()
        for (dir in candidates(context)) {
            // 让应用自己把目录建出来（adb push 建的目录可能被 FUSE 按 uid 隐藏）
            if (!dir.exists()) {
                runCatching { dir.mkdirs() }
            }
            val exists = dir.isDirectory
            val canRead = exists && dir.canRead()
            val gguf = try {
                dir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
                    .orEmpty()
            } catch (t: Throwable) {
                Log.e(TAG, "scan $dir failed", t)
                emptyList()
            }
            Log.i(
                TAG,
                "scan ${dir.absolutePath}: exists=$exists canRead=$canRead gguf=${gguf.size}",
            )
            tried += "${dir.absolutePath}  (exists=$exists, canRead=$canRead, gguf=${gguf.size})"
            if (gguf.isNotEmpty()) {
                // 优先最大的：同目录混放 1.7B/2B/4B 时，能装的机器直接用最大的
                val best = gguf.maxByOrNull { it.length() }!!
                Log.i(TAG, "model picked: ${best.absolutePath} (${best.length()} B), candidates=${gguf.size}")
                return ModelPick.Found(best, dir, best.length() / (1024 * 1024), gguf.size)
            }
        }
        Log.i(TAG, "no gguf found; tried=$tried")
        return ModelPick.Missing(tried)
    }
}

private fun statusText(pick: ModelPick): String = when (pick) {
    is ModelPick.Found -> "未加载（点下面按钮；加载后本机常驻）"
    is ModelPick.Missing -> "没有可用模型"
}

private const val TAG = "LivettsChat"

/**
 * 卡带人格（docs/assets/PERSONA_PORT.md §1.2，HK416 卡原文，逐字）。
 * 第 3 行 `/no_think` 是 system prompt 的一部分，不是注释。
 */
private const val SYSTEM_PROMPT = "あなたは少女前線のHK416。ツンデレで指揮官に忠実。\n" +
    "返答は「日本語|||中国語」の1行だけ。動作描写は禁止。\n" +
    "例:「おはよう」→「ふん、遅いわよ。|||哼，好慢啊。」\n" +
    "/no_think"
