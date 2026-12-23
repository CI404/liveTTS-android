package com.livetts.android.live2d

import android.content.Context
import com.livetts.android.core.CardStore
import com.livetts.android.core.live2d.AutoMatchResult
import com.livetts.android.core.live2d.AvatarBinding
import com.livetts.android.core.live2d.BindingState
import com.livetts.android.core.live2d.Live2DBindings
import com.livetts.android.core.live2d.Live2DLibrary
import com.livetts.android.core.live2d.Live2DRoot
import com.livetts.android.core.live2d.Live2DLibrary.SkippedModel
import com.livetts.android.core.live2d.VirtualLive2D
import java.io.File
import java.time.Instant

/**
 * 外置 Live2D 模型库的 Android 门面（负责真实路径、同步与绑定落盘；扫描/匹配/合并本身在
 * `core/live2d` 的纯 Kotlin 实现里）。
 *
 * 库根：`context.getExternalFilesDir(null)/live2d`；外部存储不可用、**或实际不可读写**时回落
 * `filesDir/live2d`（判断逻辑见纯 Kotlin 的 `Live2DRoot`：mkdirs + 写探针读回）。
 * 真机上就是 `/storage/emulated/0/Android/data/com.livetts.android/files/live2d/`，与
 * `lcard-import/`、模型文件同在 App 专属外部目录下（文件管理/USB/adb 可放入；Android 11+
 * 系统文件管理器可能限制访问 Android/data，可用下方 SAF 导入或 adb）。
 *
 * 绑定文件：`context.filesDir/live2d_bindings.json`（App 私有、唯一可写）；库根下的 `bindings.json`
 * 为打包器只读输入。所有会改动绑定文件的操作在 [lock] 内完成读改写；所有磁盘 IO 都应从
 * 工作线程调用（[AvatarLoader] / 模型库页都如此）。
 */
object AvatarLibrary {

    const val ROOT_DIR: String = "live2d"
    private val lock = Any()

    @Volatile
    private var cachedModels: List<Live2DLibrary.Live2DModelInfo>? = null

    @Volatile
    private var cachedSkipped: List<SkippedModel> = emptyList()

    @Volatile
    private var fallbackWarned: Boolean = false

    /**
     * 模型库根目录（mkdirs）。
     *
     * 外部目录「存在但不可读写」时回落私有目录：只在第一次回落时打一条警告，避免每次扫描刷屏。
     */
    fun root(context: Context): File {
        val externalBase = runCatching { context.getExternalFilesDir(null) }.getOrNull()
        val (dir, external) = Live2DRoot.choose(externalBase, context.filesDir)
        if (!external && externalBase != null && !fallbackWarned) {
            fallbackWarned = true
            AvatarLog.w(
                "external live2d dir unusable: ${File(externalBase, ROOT_DIR).absolutePath}; " +
                    "fallback to ${dir.absolutePath}",
            )
        }
        if (!dir.isDirectory) {
            AvatarLog.e("library root mkdirs failed: ${dir.absolutePath}")
        }
        return dir
    }

    /** 是否正在使用 App 专属外部目录（false = 回落到 filesDir/live2d）。 */
    fun usesExternalStorage(context: Context): Boolean = Live2DRoot.choose(
        externalBase = runCatching { context.getExternalFilesDir(null) }.getOrNull(),
        privateFilesDir = context.filesDir,
    ).second

    fun cachedModels(): List<Live2DLibrary.Live2DModelInfo> = cachedModels.orEmpty()

    fun cachedSkipped(): List<SkippedModel> = cachedSkipped

    data class SyncResult(
        val root: File,
        val models: List<Live2DLibrary.Live2DModelInfo>,
        val skipped: List<SkippedModel>,
        val state: BindingState,
        val modelsWritten: Boolean,
        val mergedCount: Int,
        val autoBound: List<String>,
        /** 绑定状态是否已可靠落盘（没有变化也算 true） */
        val saved: Boolean,
        val error: String?,
    )

    /**
     * 扫描模型库 → 写 models.json（失败不影响后续）→ 读只读 bindings.json 并合并进 App 绑定状态
     * → 给「有 hint + 无内嵌 + 无绑定 + 未 dismissed」的卡自动匹配（只写 high 且唯一领先的 auto 候选）。
     * 幂等；永不抛（内部 IO 全部兜底）。必须在工作线程调用。
     */
    fun sync(
        context: Context,
        cards: List<CardStore.Card> = CardStore.list(context),
    ): SyncResult = synchronized(lock) {
        val root = root(context)
        val scan = Live2DLibrary.scan(root) { msg -> AvatarLog.w("scan: $msg") }
        AvatarLog.i(
            "scan: root=${root.absolutePath} models=${scan.models.size} skipped=${scan.skipped.size} " +
                "ids=${scan.models.map { it.modelId }}",
        )
        val modelsWritten = Live2DLibrary.writeModelsManifest(root, scan.models) { msg ->
            AvatarLog.w("models: $msg")
        }
        val existing = Live2DBindings.readApp(context.filesDir) { msg -> AvatarLog.w("bindings: $msg") }
        val packager = Live2DBindings.readPackager(root) { msg -> AvatarLog.w("bindings.json: $msg") }
        val now = Instant.now().toString()
        val merged = Live2DBindings.mergeState(existing, packager, scan.models, now)
        val auto: AutoMatchResult = Live2DBindings.autoMatchState(merged.state, cards, scan.models, now)
        val next = auto.state
        var saved = true
        var error: String? = null
        if (next != existing) {
            saved = Live2DBindings.writeApp(context.filesDir, next) { msg -> AvatarLog.w("bindings: $msg") }
            if (!saved) error = "无法写入 ${Live2DBindings.APP_FILE}（请检查存储空间后重试）"
        }
        val state = if (saved) next else existing
        cachedModels = scan.models
        cachedSkipped = scan.skipped
        // 只有已成功落盘的合并/自动匹配才对外报告（写失败时不假装成功；扫描/清单结果仍有效）
        val effectiveMerged = if (saved) merged.mergedCount else 0
        val effectiveAuto = if (saved) auto.autoBound else emptyList()
        if (effectiveMerged > 0) {
            AvatarLog.i(
                "binding merge: merged=$effectiveMerged from ${Live2DBindings.PACKAGER_FILE} (read-only)",
            )
        }
        effectiveAuto.forEach { AvatarLog.i("binding auto: $it source=auto confirmed=false") }
        AvatarLog.i(
            "sync: modelsWritten=$modelsWritten merged=$effectiveMerged auto=${effectiveAuto.size} " +
                "saved=$saved error=${error ?: "none"}",
        )
        SyncResult(
            root = root,
            models = scan.models,
            skipped = scan.skipped,
            state = state,
            modelsWritten = modelsWritten,
            mergedCount = effectiveMerged,
            autoBound = effectiveAuto,
            saved = saved,
            error = error,
        )
    }

    fun readBindings(context: Context): BindingState =
        Live2DBindings.readApp(context.filesDir) { msg -> AvatarLog.w("bindings: $msg") }

    private fun modelsForBinding(context: Context): List<Live2DLibrary.Live2DModelInfo> {
        cachedModels?.let { return it }
        val scan = Live2DLibrary.scan(root(context)) { msg -> AvatarLog.w("scan: $msg") }
        cachedModels = scan.models
        cachedSkipped = scan.skipped
        return scan.models
    }

    /**
     * 用户显式绑定：source=user、confirmed=true、清除 dismissed。模型必须存在于当前库。
     * 写盘失败返回 false（不更新任何内存状态、不假装成功）。
     */
    fun setUserBinding(
        context: Context,
        cardId: String,
        modelId: String,
        confidence: String = "high",
        basis: List<String> = listOf("user"),
    ): Boolean {
        synchronized(lock) {
            val cid = cardId.trim()
            if (cid.isEmpty() || !VirtualLive2D.isSafeModelId(modelId)) {
                AvatarLog.w("binding: invalid user binding card=$cardId model=$modelId")
                return false
            }
            val models = modelsForBinding(context)
            if (models.none { it.modelId == modelId }) {
                AvatarLog.w("binding: reject card=$cid model=$modelId (model not in library)")
                return false
            }
            val existing = readBindings(context)
            val next = Live2DBindings.withUserBinding(
                existing,
                cid,
                modelId,
                Instant.now().toString(),
                confidence,
                basis,
            )
            if (next == existing) return true
            val ok = Live2DBindings.writeApp(context.filesDir, next) { msg -> AvatarLog.w("bindings: $msg") }
            AvatarLog.i(
                "binding card=$cid model=$modelId source=user confirmed=true " +
                    "basis=${basis.joinToString("/")} persisted=$ok",
            )
            return ok
        }
    }

    /** 用户确认一个 auto/packager 绑定：升级为 user/confirmed，保留原依据。 */
    fun confirmBinding(context: Context, cardId: String): Boolean {
        synchronized(lock) {
            val cid = cardId.trim()
            if (cid.isEmpty()) return false
            val existing = readBindings(context)
            val b = existing.bindings[cid] ?: run {
                AvatarLog.w("binding confirm: no binding for card=$cid")
                return false
            }
            val models = modelsForBinding(context)
            if (models.none { it.modelId == b.modelId }) {
                AvatarLog.w("binding confirm: reject card=$cid model=${b.modelId} (model not in library)")
                return false
            }
            val next = Live2DBindings.withConfirmedBinding(existing, cid, Instant.now().toString())
            if (next == existing) return true
            val ok = Live2DBindings.writeApp(context.filesDir, next) { msg -> AvatarLog.w("bindings: $msg") }
            AvatarLog.i(
                "binding card=$cid model=${b.modelId} source=user confirmed=true " +
                    "(confirmed pending binding) persisted=$ok",
            )
            return ok
        }
    }

    /** 「解除绑定」/「不绑定」：删除绑定 + 记入 dismissed（之后不再 auto/packager）。 */
    fun declineBinding(context: Context, cardId: String): Boolean {
        synchronized(lock) {
            val cid = cardId.trim()
            if (cid.isEmpty()) return false
            val existing = readBindings(context)
            val next = Live2DBindings.withDeclinedBinding(existing, cid)
            if (next == existing) {
                AvatarLog.i("binding card=$cid removed=false dismissed=true (already unbound)")
                return true
            }
            val ok = Live2DBindings.writeApp(context.filesDir, next) { msg -> AvatarLog.w("bindings: $msg") }
            AvatarLog.i("binding card=$cid removed=true dismissed=true source=declined persisted=$ok")
            return ok
        }
    }

    /** 给 debug/诊断用：把一条绑定压成一行。 */
    fun describeBinding(cardId: String, b: AvatarBinding?): String =
        if (b == null) "card=$cardId binding=none" else {
            "card=$cardId model=${b.modelId} source=${b.source} confirmed=${b.confirmed} " +
                "basis=${b.basis.joinToString("/")}"
        }
}
