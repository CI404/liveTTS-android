package com.livetts.android.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.livetts.android.nativellama.LlamaNative
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 进程级 LLM 会话（A12）。
 *
 * ---------------------------------------------------------------------------
 * 为什么必须有这一层（这是 A9 实测出来的真问题，别再退回页面级）
 * ---------------------------------------------------------------------------
 * 旧 `chat/ChatScreen.kt` 把「模型已加载」放在 `remember { mutableStateOf(false) }` 里。
 * Compose 的 `remember` 生命周期 = 这个 composable 在树上的时间。既然"页面"只是
 * `MainActivity` 里的条件渲染，**离开对话页再回来 = 模型被卸载**：
 *
 * ```
 * 用户：进对话页 → 加载 2B（1.6 s）→ 回首页 → 再进对话页
 * 结果：又要点一次"加载模型"，重载 2.4 GB 权重 1.6 s + warm 快照重建 6.4 s
 * ```
 *
 * 角色伴侣 App 的用户会在「角色页 / 对话页 / 设置页」之间来回切，这种代价不可接受。
 * 所以模型状态与 `LlamaNative` 调用全部搬到这里：一个 `object`（进程内单例），
 * 与界面生命周期完全解耦。页面只读 [status]、调 [ensureLoaded] / [generate]。
 *
 * ---------------------------------------------------------------------------
 * 线程模型（照抄旧对话页的实测结论，别改成 JNI 回调）
 * ---------------------------------------------------------------------------
 *  - **加载**、**生成**都在单线程 executor（`livetts-llm`）里跑；`nativeInit` /
 *    `nativeGenerate` 是阻塞调用，绝不能碰主线程。
 *  - 流式文本靠**轮询**：`livetts-llm-poll` 线程每 25 ms（首字敏感期）/ 60 ms
 *    读一次 `LlamaNative.partial()`，与旧对话页、鸿蒙版 `getPartial()` 同构。
 *    为什么不用 JNI 回调：见 `native/llama_jni.cpp` 文件头（省掉 AttachCurrentThread
 *    与跨线程异常处理，只共享一个 std::string）。
 *  - 回调（[GenerateListener]）在 `livetts-llm-poll` 线程上串行触发，**不要在里面阻塞**
 *    （重活丢给别的线程；TTS 已经由 [ConversationController] 的语音线程异步排队）。
 *  - [status] 的观察者统一回主线程（Compose 改 state 必须主线程）。
 *
 * ---------------------------------------------------------------------------
 * 模型发现
 * ---------------------------------------------------------------------------
 * 沿用旧对话页的四条候选路径（顺序即优先级，取目录里**最大**的 .gguf）：
 *   1. `context.getExternalFilesDir(null)/models`      —— 应用私有外部目录（首选，`adb push` 目标）
 *   2. `context.filesDir/models`                       —— 内部目录（外部目录被 FUSE 藏文件时的退路）
 *   3. `/sdcard/Download/livetts-models`               —— 公共下载目录
 *   4. `/sdcard/Android/data/com.livetts.android/files/models` —— 第 1 条的绝对路径写法
 *
 * 不改 `nativellama/`：这里只是它的调用方。
 */
object LlmSession {

    const val TAG = "LivettsLlm"

    /** 模型选择的持久化（设置页"模型选择"用；下次启动沿用用户选的，而不是"最大的"）。 */
    private const val PREFS = "livetts_llm"
    private const val KEY_MODEL_PATH = "model_path"

    // ------------------------------------------------------------------
    // 对外状态
    // ------------------------------------------------------------------

    /** 模型生命周期。`NO_MODEL` / `FAILED` 是终态，只有重新 [load] 才会离开。 */
    enum class State {
        /** 还没扫过目录 */
        NEW,

        /** 扫过了，但没有 .gguf */
        NO_MODEL,

        /** 正在加载（`nativeInit` 阻塞中） */
        LOADING,

        /** 已加载，可以生成 */
        READY,

        /** 加载失败（[Status.error] 有人话原因） */
        FAILED,
    }

    /**
     * 一份不可变状态快照。**Compose 侧只读这个**，不要在 UI 里读 `LlamaNative`。
     *
     * @property modelName 选中的文件名
     * @property modelPath 绝对路径（排查"到底用了哪个模型"只能看它）
     * @property modelMb 文件大小（MB）
     * @property info `LlamaNative.modelInfo()`（描述/参数量/量化/KV/线程）
     * @property error 加载失败原因；null = 没有错误
     * @property rssMb `/proc/self/status` VmRSS
     * @property loadMs 上次加载耗时（毫秒，0 = 还没加载过）
     * @property loadCount 本进程成功加载次数（**门禁 A 靠它证明"没有第二次 init"**）
     * @property generating 是否正在生成（与 [state] 正交：READY + generating = 正在出词）
     */
    data class Status(
        val state: State = State.NEW,
        val modelName: String? = null,
        val modelPath: String? = null,
        val modelMb: Long = 0L,
        val info: String = "",
        val error: String? = null,
        val rssMb: Int = -1,
        /** 进程峰值 RSS（/proc/self/status VmHWM，MB；-1 = 没读到）。加载/生成/卸载后刷新，用来对照内存峰值。 */
        val peakRssMb: Int = -1,
        val loadMs: Long = 0L,
        val loadCount: Int = 0,
        val generating: Boolean = false,
        /** 没有模型时给用户看的人话：该 push 到哪、用什么命令 */
        val hint: String = "",
    ) {
        val isLoaded: Boolean get() = state == State.READY && error == null
    }

    /** 一次生成的完整结果（[error] 非 null 时 [raw] 是已经吐出来的部分）。 */
    data class GenerateResult(
        val raw: String,
        val error: String?,
        val stats: String,
        val firstTokenMs: Long,
        val totalMs: Long,
    ) {
        val ok: Boolean get() = error == null
    }

    /**
     * 流式回调。**都在 `livetts-llm-poll` 线程上串行调用**，实现方不要阻塞。
     *
     * 顺序保证：`onPartial(text)` 0..N 次（只增不减的全文快照，不是增量）→ `onDone(结果)` 一次。
     * [onPartial] 的 `text` 与 [onDone] 里的 `raw` 都是"到目前为止的全文"，
     * 可以直接喂 `ReplyParser.parse(partial)`。
     */
    interface GenerateListener {
        fun onPartial(text: String)
        fun onDone(result: GenerateResult)
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private val main = Handler(Looper.getMainLooper())

    private val llmWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetts-llm").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private val pollWorker = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "livetts-llm-poll").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private val observers = ArrayList<(Status) -> Unit>()

    /** 正在生成 / 加载（同一时刻只允许一个 LlamaNative 调用碰 context） */
    private val busy = AtomicBoolean(false)

    /** 状态代号：任何异步回调落地前先比对它，避免"上一轮加载的回调覆盖本轮状态" */
    private val generation = AtomicInteger(0)

    @Volatile
    private var snapshot: Status = Status()

    /** 最近一次扫描的目录列表（给缺失提示用） */
    @Volatile
    private var triedDirs: List<String> = emptyList()

    /** 当前模型文件路径（null = 没有） */
    @Volatile
    private var modelFile: File? = null

    val status: Status get() = snapshot

    /** 生成是否在进行中 */
    val generating: Boolean get() = snapshot.generating

    // ------------------------------------------------------------------
    // 状态广播
    // ------------------------------------------------------------------

    /**
     * 注册状态观察者，返回注销函数。
     *
     * 观察者固定回主线程调用（Compose 的 `mutableStateOf` 只能主线程写）。
     * 注册时会**立即用当前状态回调一次**，所以页面不需要自己再读一次 [status]。
     */
    fun addObserver(observer: (Status) -> Unit): () -> Unit {
        synchronized(observers) { observers.add(observer) }
        main.post { observer(snapshot) }
        return { synchronized(observers) { observers.remove(observer) } }
    }

    private fun publish(next: Status) {
        snapshot = next
        val copy = synchronized(observers) { observers.toList() }
        main.post { copy.forEach { runCatching { it(next) } } }
    }

    // ------------------------------------------------------------------
    // 模型发现 / 加载
    // ------------------------------------------------------------------

    /**
     * 候选目录（与旧 `ChatScreen.ChatModels.candidates` 逐条一致，别改顺序）。
     * 每个目录都会尝试 `mkdirs()`：`adb push` 建出来的目录可能被 FUSE 按 uid 隐藏。
     */
    fun candidates(context: Context): List<File> {
        val appExt = context.getExternalFilesDir(null)?.let { File(it, "models") }
        val internal = File(context.filesDir, "models")
        val downloads = File("/sdcard/Download/livetts-models")
        val scoped = File("/sdcard/Android/data/com.livetts.android/files/models")
        return listOfNotNull(appExt, internal, downloads, scoped).distinctBy { it.absolutePath }
    }

    /** 一个可选的模型文件（设置页的"模型选择"列表项）。 */
    data class ModelChoice(
        val name: String,
        val path: String,
        val sizeMb: Long,
        /**
         * 文件本身的问题（null = 看起来是完整 GGUF）。
         * 只做**廉价**检查：太小 / magic 不是 GGUF —— 加载时 native 还会再校验一次。
         */
        val problem: String? = null,
    ) {
        val label: String get() = "$name  ${sizeMb} MB"
    }

    /**
     * 列出一个文件"像不像完整 GGUF"（廉价检查，只读头 4 字节 + 大小下限）。
     * 返回 null = 正常；否则返回给用户看的原因。
     */
    private fun ggufProblem(f: File): String? {
        val mb = f.length() / (1024L * 1024L)
        if (f.length() < 1024L * 1024L) return "文件太小（$mb MB），可能没下载完"
        return try {
            val magic = ByteArray(4)
            FileInputStream(f).use { it.read(magic) }
            if (String(magic, Charsets.US_ASCII) != "GGUF") {
                "不是 GGUF 模型文件（文件头不对）"
            } else {
                null
            }
        } catch (t: Throwable) {
            "读取失败：${t.message}"
        }
    }

    /**
     * 列出所有候选目录里的 `.gguf`（**只读扫描，不加载**）。
     *
     * 与 [discover] 共用 [candidates] 的四条路径：设置页要让用户看到"设备上到底有哪些模型"，
     * 否则"自动挑最大"的机器上，用户根本不知道还有别的可选。
     */
    fun listModels(context: Context): List<ModelChoice> {
        val out = LinkedHashMap<String, ModelChoice>()
        for (dir in candidates(context)) {
            if (!dir.exists()) runCatching { dir.mkdirs() }
            val files = try {
                dir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
                    .orEmpty()
            } catch (t: Throwable) {
                Log.e(TAG, "listModels scan $dir failed", t)
                emptyList()
            }
            Log.i(TAG, "listModels ${dir.absolutePath}: ${files.size} gguf -> " +
                files.joinToString { it.name })
            for (f in files) {
                out[f.absolutePath] = ModelChoice(
                    f.name,
                    f.absolutePath,
                    f.length() / (1024L * 1024L),
                    ggufProblem(f),
                )
            }
        }
        return out.values.sortedByDescending { it.sizeMb }
    }

    /** 用户上次选中的模型路径（SharedPreferences）；文件不在就返回 null。 */
    fun persistedModelPath(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_MODEL_PATH, null) ?: return null
        val f = File(path)
        return if (f.isFile) path else null
    }

    private fun persistModelPath(context: Context, path: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODEL_PATH, path).apply()
        Log.i(TAG, "model preference saved: $path")
    }

    /**
     * 设置页点选模型 → 切换模型。
     *
     * 三条安全规则（真机上 2B/4B 同时存在时，切换是最容易 OOM 的路径）：
     *  1. **生成中拒绝切换**（`nativeGenerate` 跑着的时候 `nativeFree` 是未定义行为）；
     *  2. 切换必须在同一个 worker 线程上 **先 `free()` 再 `initModel()`** —— 旧的 2.4 GB
     *     必须先还掉，否则新旧叠加直接 OOM；
     *  3. **失败回滚**：新模型加载失败时重新加载旧模型，绝不让用户"点了切换之后没有模型"。
     *
     * @return false = 没受理（生成中/正在加载/文件不存在）；受理后结果看 [status]
     */
    fun switchModel(context: Context, path: String): Boolean {
        val ctx = context.applicationContext
        val target = File(path)
        if (!target.isFile) {
            Log.w(TAG, "switch refused: not a file: $path")
            return false
        }
        if (snapshot.generating) {
            Log.w(TAG, "switch refused: generation running")
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            Log.w(TAG, "switch refused: another load in flight")
            return false
        }
        val previousPath = snapshot.modelPath
        val myGen = generation.incrementAndGet()
        // UI 立刻进入"正在加载 <名字>…"状态（设置页据此显示，别让用户以为卡死）
        publish(
            snapshot.copy(
                state = State.LOADING,
                modelName = target.name,
                error = null,
                hint = "",
                generating = false,
            ),
        )
        Log.i(
            TAG,
            "switch start: ${target.name} (${target.length()} B) previous=${previousPath ?: "-"} " +
                "${describe()}",
        )
        llmWorker.execute {
            val rssBefore = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
            val freeT0 = System.currentTimeMillis()
            runCatching { LlamaNative.free() }
            val freeMs = System.currentTimeMillis() - freeT0
            val rssFreed = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
            Log.i(
                TAG,
                "switch: freed old model in ${freeMs} ms, rss $rssBefore -> $rssFreed MB",
            )
            val t0 = System.currentTimeMillis()
            val err = try {
                LlamaNative.initModel(target.absolutePath)
            } catch (t: Throwable) {
                "JNI 调用异常：${t.javaClass.simpleName}: ${t.message}"
            }
            val loadMs = System.currentTimeMillis() - t0
            if (generation.get() != myGen) {
                Log.i(TAG, "switch finished but was superseded; ignoring")
                busy.set(false)
                return@execute
            }
            if (err == null) {
                val info = runCatching { LlamaNative.modelInfo() }.getOrDefault("")
                val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
                val peak = peakRssMb()
                modelFile = target
                persistModelPath(ctx, target.absolutePath)
                busy.set(false)
                Log.i(
                    TAG,
                    "model loaded (switch): ${target.name} in $loadMs ms info=$info " +
                        "rss=$rssBefore -> $rssFreed(freed) -> $rss MB",
                )
                // 新增独立一行（不改旧日志格式，避免门禁正则失配）：先 free 旧模型再 init，峰值用于验证没有新旧叠加。
                Log.i(TAG, "mem switch: before=${rssBefore}MB freed=${rssFreed}MB after=${rss}MB peak=${peak}MB")
                publish(
                    snapshot.copy(
                        state = State.READY,
                        modelName = target.name,
                        modelPath = target.absolutePath,
                        modelMb = target.length() / (1024L * 1024L),
                        info = info,
                        error = null,
                        rssMb = rss,
                        peakRssMb = peak,
                        loadMs = loadMs,
                        loadCount = snapshot.loadCount + 1,
                        generating = false,
                    ),
                )
            } else {
                // ---- 回滚：把旧模型重新装回来 ----
                Log.e(TAG, "switch FAILED: ${target.name} -> $err; rolling back to $previousPath")
                val rollbackErr = if (previousPath != null) {
                    try {
                        LlamaNative.initModel(previousPath)
                    } catch (t: Throwable) {
                        "JNI 异常：${t.message}"
                    }
                } else {
                    "no previous model"
                }
                val rollbackOk = previousPath != null && rollbackErr == null
                val info = runCatching { LlamaNative.modelInfo() }.getOrDefault("")
                val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
                val peak = peakRssMb()
                if (rollbackOk) modelFile = File(previousPath!!) else modelFile = null
                busy.set(false)
                Log.i(TAG, "switch rollback: ok=$rollbackOk err=$rollbackErr rss=$rss MB")
                Log.i(TAG, "mem switch rollback: rss=$rss MB peak=$peak MB ok=$rollbackOk")
                publish(
                    snapshot.copy(
                        state = if (rollbackOk) State.READY else State.FAILED,
                        modelName = if (rollbackOk) File(previousPath!!).name else target.name,
                        modelPath = if (rollbackOk) previousPath else null,
                        info = if (rollbackOk) info else "",
                        error = if (rollbackOk) null else "切换失败: $err，恢复失败: $rollbackErr",
                        hint = if (rollbackOk) "新模型加载失败，已恢复原模型：$err" else "",
                        rssMb = rss,
                        peakRssMb = peak,
                        loadMs = if (rollbackOk) snapshot.loadMs else 0L,
                        generating = false,
                    ),
                )
            }
        }
        return true
    }

    private fun discover(context: Context): File? {
        val tried = ArrayList<String>()
        for (dir in candidates(context)) {
            if (!dir.exists()) runCatching { dir.mkdirs() }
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
                "scan ${dir.absolutePath}: isDir=${dir.isDirectory} canRead=${dir.canRead()} gguf=${gguf.size}",
            )
            tried += "${dir.absolutePath}  (isDir=${dir.isDirectory}, gguf=${gguf.size})"
            if (gguf.isNotEmpty()) {
                // 只从**看起来是完整 GGUF** 的文件里挑：坏文件（没下完/不是模型）不能
                // 因为"最小"就被优先选中（否则首次启动会撞到半截文件，报"加载失败"）。
                val valid = gguf.filter { ggufProblem(it) == null }
                val pool = if (valid.isNotEmpty()) valid else gguf
                val best = if (valid.isNotEmpty()) {
                    // 用户决策"先快"：无偏好时取最小的可达 gguf
                    pool.minByOrNull { it.length() }!!
                } else {
                    // 全都不像 GGUF：仍然挑一个交给 native，让它给出真实错误（如实暴露）
                    pool.maxByOrNull { it.length() }!!
                }
                Log.i(
                    TAG,
                    "model picked (smallest=fastest default): ${best.absolutePath} " +
                        "(${best.length()} B) of ${gguf.size}, valid=${valid.size}",
                )
                return best
            }
        }
        triedDirs = tried
        Log.i(TAG, "no gguf found; tried=$tried")
        return null
    }

    /**
     * 确保模型可用：已加载直接返回；正在加载则什么都不做（幂等，随便调）。
     *
     * **这是页面进入时调的那一个**。它不阻塞调用方，结果通过 [addObserver] 回来。
     * 之所以要做成幂等而不是"页面上有个加载按钮"：角色伴侣的用户会在三个页面之间
     * 来回切，任何一次切换都不该触发第二次加载（门禁 A）。
     *
     * @param force 重新扫目录并重载（设置页"重新扫描/重新加载"用）。用于换模型
     *   或把模型重新 push 进来之后的场景；会先 [free]。
     */
    fun ensureLoaded(context: Context, force: Boolean = false) {
        val ctx = context.applicationContext
        val cur = snapshot
        if (!force) {
            when (cur.state) {
                State.READY -> return
                State.LOADING -> return
                State.FAILED, State.NO_MODEL -> {
                    // 失败/没模型时也允许重试，但不要因为一次重建就狂扫目录：
                    // 只在显式调用（进页面的 LaunchedEffect / 点重试）时重扫，代价可忽略。
                }
                State.NEW -> Unit
            }
        }
        if (!busy.compareAndSet(false, true)) {
            Log.i(TAG, "ensureLoaded ignored: another load/generate is running")
            return
        }
        val myGen = generation.incrementAndGet()
        publish(snapshot.copy(state = State.LOADING, error = null, hint = ""))
        llmWorker.execute {
            var measured = 0L
            try {
                if (force) {
                    // free 必须在同一个线程（native 侧不是线程安全的）
                    runCatching { LlamaNative.free() }
                    modelFile = null
                }
                // 优先用户上次选中的模型（设置页的"模型选择"持久化），其次才自动挑最大的
                val persisted = persistedModelPath(ctx)
                if (persisted != null) Log.i(TAG, "using persisted model: $persisted")
                val file = modelFile
                    ?: persisted?.let { File(it) }
                    ?: discover(ctx)
                if (file == null) {
                    busy.set(false)
                    if (generation.get() == myGen) {
                        publish(
                            snapshot.copy(
                                state = State.NO_MODEL,
                                modelName = null,
                                modelPath = null,
                                modelMb = 0L,
                                info = "",
                                error = null,
                                hint = missingHint(),
                            ),
                        )
                    }
                    return@execute
                }
                Log.i(TAG, "init: ${file.absolutePath} (${file.length()} B)")
                val rssBefore = runCatching { rssMb() }.getOrDefault(-1)
                val t0 = System.currentTimeMillis()
                val err = try {
                    LlamaNative.initModel(file.absolutePath)
                } catch (t: Throwable) {
                    "JNI 调用异常：${t.javaClass.simpleName}: ${t.message}"
                }
                measured = System.currentTimeMillis() - t0
                val info = runCatching { LlamaNative.modelInfo() }.getOrDefault("")
                val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
                val peak = peakRssMb()
                modelFile = if (err == null) file else null
                busy.set(false)
                if (generation.get() != myGen) {
                    Log.i(TAG, "load finished but was superseded; ignoring")
                    return@execute
                }
                if (err == null) {
                    Log.i(TAG, "model loaded: ${file.name} in ${measured} ms info=$info rss=${rss}MB")
                } else {
                    Log.e(TAG, "load failed in ${measured} ms: $err")
                }
                // 新增独立一行：加载前 RSS / 加载后 RSS / 进程历史峰值 VmHWM（判断新旧模型是否叠加、repack 双份是否顶峰）。
                Log.i(TAG, "mem load: before=${rssBefore}MB after=${rss}MB peak=${peak}MB ok=${err == null}")
                publish(
                    snapshot.copy(
                        state = if (err == null) State.READY else State.FAILED,
                        modelName = file.name,
                        modelPath = file.absolutePath,
                        modelMb = file.length() / (1024L * 1024L),
                        info = info,
                        error = err,
                        rssMb = rss,
                        peakRssMb = peak,
                        loadMs = if (err == null) measured else 0L,
                        loadCount = snapshot.loadCount + if (err == null) 1 else 0,
                        generating = false,
                        hint = if (err == null) "" else missingHint(),
                    ),
                )
            } catch (t: Throwable) {
                measured = if (measured == 0L) -1L else measured
                busy.set(false)
                Log.e(TAG, "load crashed", t)
                publish(
                    snapshot.copy(
                        state = State.FAILED,
                        error = "${t.javaClass.simpleName}: ${t.message}",
                        loadMs = 0L,
                        generating = false,
                    ),
                )
            }
        }
    }

    private fun missingHint(): String = buildString {
        append("没找到 .gguf 模型。以下目录都试过了：\n")
        triedDirs.forEach { append("- ").append(it).append('\n') }
        append("push 命令（推荐第 1 个位置）：\n")
        append("adb push <本地模型>.gguf /sdcard/Android/data/com.livetts.android/files/models/")
    }

    /**
     * 卸载模型（设置页用；也会放掉 A9 的 warm 快照那块 native 内存）。
     *
     * 生成中拒绝执行 —— `nativeFree` 与 `nativeGenerate` 并发是未定义行为。
     */
    fun free(): Boolean {
        if (snapshot.generating) {
            Log.w(TAG, "free refused: generation running")
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            Log.w(TAG, "free refused: load in flight")
            return false
        }
        generation.incrementAndGet()
        llmWorker.execute {
            try {
                runCatching { LlamaNative.free() }
            } finally {
                modelFile = null
                busy.set(false)
                val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
                val peak = peakRssMb()
                Log.i(TAG, "model freed")
                Log.i(TAG, "mem free: rss=$rss MB peak=$peak MB")
                publish(
                    snapshot.copy(
                        state = State.NEW,
                        info = "",
                        error = null,
                        rssMb = rss,
                        peakRssMb = peak,
                        generating = false,
                        hint = "",
                    ),
                )
            }
        }
        return true
    }

    // ------------------------------------------------------------------
    // 生成
    // ------------------------------------------------------------------

    /**
     * 起一轮生成。**立即返回**：`true` = 已受理，`false` = 正忙/没模型（此时 [listener]
     * 不会被调用，调用方自己提示）。
     *
     * 内部流程（全在 `livetts-llm` 线程）：
     * `nativeGenerate(system, user)` 阻塞到 decode 完 → 结束后把 0|done 的最终文本交给回调。
     * 同时 `livetts-llm-poll` 线程轮询 `nativePartial()` 推 [GenerateListener.onPartial]。
     *
     * @param system 人格（PersonaPrompts.buildSystem 的结果；A9 的 warm 快照边界就是它，
     *   所以**同一份 system 字符串重复用**才走快照快路；换 system 会重建快照）
     * @param user 本轮用户文本（PersonaPrompts.buildUser；情境跟在这里，不进 system）
     * @param maxTokens 上限（默认 `LlamaNative.MAX_TOKENS = 30`；翻译兜底时给 40）
     */
    fun generate(
        system: String,
        user: String,
        maxTokens: Int = LlamaNative.MAX_TOKENS,
        listener: GenerateListener,
    ): Boolean {
        if (!snapshot.isLoaded) {
            Log.w(TAG, "generate refused: model not loaded (state=${snapshot.state})")
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            Log.w(TAG, "generate refused: busy")
            return false
        }
        publish(snapshot.copy(generating = true))
        val startedAt = System.currentTimeMillis()
        var firstTokenMs = -1L
        // 本轮专属的「完成标志 + 结果槽」：必须是局部变量，不能是共享字段。
        // 上一轮的轮询线程最长还会睡 60 ms 才收尾；若新一轮在这段窗口里被受理（busy 已放开），
        // 共享槽会被清空/覆盖 → 上一轮的 onDone 直接丢失（或 onDone 拿到别的轮次的结果）。
        val finished = AtomicBoolean(false)
        val pendingDone = java.util.concurrent.atomic.AtomicReference<GenerateResult?>(null)

        // 生成线程：nativeGenerate 阻塞到结束
        llmWorker.execute {
            val err = try {
                LlamaNative.generate(system, user, maxTokens)
            } catch (t: Throwable) {
                "JNI 调用异常：${t.javaClass.simpleName}: ${t.message}"
            }
            val raw = runCatching { LlamaNative.partial().text }.getOrDefault("")
            val stats = runCatching { LlamaNative.stats() }.getOrDefault("")
            val rss = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)
            val ms = System.currentTimeMillis() - startedAt
            Log.i(
                TAG,
                "generate done: err=${err ?: "none"} ms=$ms first=${firstTokenMs}ms " +
                    "rss=${rss}MB stats=$stats raw=<<<$raw>>>",
            )
            // 顺序：先把结果挂到 pendingDone，再置 finished —— 轮询线程看到 finished
            // 之后立刻取 pendingDone，反过来的话会取到 null 而丢掉 onDone。
            val result = GenerateResult(raw, err, stats, firstTokenMs.coerceAtLeast(0L), ms)
            lastResult = result
            pendingDone.set(result)
            finished.set(true)
            busy.set(false)
            val peak = peakRssMb()
            Log.i(TAG, "mem gen: rss=$rss MB peak=$peak MB")
            publish(snapshot.copy(generating = false, rssMb = rss, peakRssMb = peak))
        }

        // 轮询线程：首字敏感期 25 ms，之后 60 ms（与鸿蒙版实测粒度一致）
        pollWorker.execute {
            val t0 = System.currentTimeMillis()
            var seen = false
            var lastText = ""
            while (!finished.get()) {
                val partial = runCatching { LlamaNative.partial() }.getOrNull()
                // partial().done == true 表示 native 还没开始这一轮（或已经结束）——
                // 此时 g_session.partial 里还是**上一轮**的全文。实测 bug：新的一轮刚发出去
                // 就把上一轮的「午后的阳光很刺眼。」当成首字推给 UI，还白白合成了一次。
                // native 在 generate 开头会 partial.clear(); partialDone=false，
                // 所以"done==false 之后读到的才是本轮文本"是可靠的。
                if (partial == null || partial.done) {
                    try {
                        Thread.sleep(10)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@execute
                    }
                    continue
                }
                val snapshotText = partial.text
                if (snapshotText.isNotEmpty() && !seen) {
                    seen = true
                    firstTokenMs = System.currentTimeMillis() - t0
                    Log.i(TAG, "first token in ${firstTokenMs} ms")
                }
                if (snapshotText != lastText) {
                    lastText = snapshotText
                    runCatching { listener.onPartial(snapshotText) }
                        .onFailure { Log.e(TAG, "onPartial threw", it) }
                }
                val elapsed = System.currentTimeMillis() - t0
                val interval = if (!seen && elapsed < 1500) 25L else 60L
                try {
                    Thread.sleep(interval)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@execute
                }
            }
            // 收尾：把最终文本（可能比最后一个 partial 完整）再推一次，然后 onDone
            val done = pendingDone.get()
            if (done != null && done.raw != lastText) {
                runCatching { listener.onPartial(done.raw) }
                    .onFailure { Log.e(TAG, "onPartial(final) threw", it) }
            }
            if (done != null) {
                // firstTokenMs 是局部 var，被生成线程读到的值可能早于最终值；以 stats 为准
                val corrected = done.copy(firstTokenMs = firstTokenMs.coerceAtLeast(0L))
                runCatching { listener.onDone(corrected) }
                    .onFailure { Log.e(TAG, "onDone threw", it) }
            }
        }
        return true
    }

    /** 停止生成（只翻原子标志，安全；已吐出的文本保留）。 */
    fun stop() {
        Log.i(TAG, "stop requested")
        runCatching { LlamaNative.stop() }
    }

    /**
     * 最近一轮的结果（只读快照；每轮的结果槽是 [generate] 里的局部 AtomicReference，
     * 不再用共享字段——否则上一轮迟到的轮询线程会被下一轮清空/覆盖）。
     */
    @Volatile
    var lastResult: GenerateResult? = null
        private set

    /** 最近一轮的 `LlamaNative.stats()`（含 prefill/decode/first/warm/reuse）。 */
    fun lastStats(): String = lastResult?.stats.orEmpty()

    fun rssMb(): Int = runCatching { LlamaNative.rssMb() }.getOrDefault(-1)

    /** `/proc/self/status` 的 VmHWM（进程历史峰值 RSS，MB）；读不到返回 -1。纯 Kotlin，不需要改 JNI。 */
    fun peakRssMb(): Int = procStatusMb("VmHWM:")

    private fun procStatusMb(key: String): Int = try {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith(key) }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()?.div(1024) ?: -1
        }
    } catch (t: Throwable) {
        -1
    }

    /** 调试用：直接把内部状态串成一行。 */
    fun describe(): String {
        val s = snapshot
        return "state=${s.state} model=${s.modelName ?: "-"} mb=${s.modelMb} " +
            "loadMs=${s.loadMs} loads=${s.loadCount} rss=${s.rssMb} gen=${s.generating}"
    }
}
