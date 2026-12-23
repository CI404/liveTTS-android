package com.livetts.android.core.live2d

import com.livetts.android.core.CardStore
import com.livetts.android.core.live2d.Live2DLibrary.Live2DModelInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * 一条卡 → Live2D 模型的绑定。
 *
 * @param source `user`（用户手选/确认）| `auto`（App 自动匹配，待确认）| `packager`（来自只读 bindings.json）
 * @param confirmed 用户是否确认过；`source=user` 恒为 true
 * @param basis 命中依据（explicit / preferredModelId / paramSig / name / motionGroups / textures / user / bindings.json …）
 * @param confidence high / medium / low（可空：用户手动绑定没有匹配置信度）
 */
data class AvatarBinding(
    val modelId: String,
    val source: String = SOURCE_AUTO,
    val confirmed: Boolean = false,
    val boundAt: String = "",
    val basis: List<String> = emptyList(),
    val confidence: String? = null,
) {
    /** 已有的用户选择 / 已确认绑定：任何外部合并都不得覆盖。 */
    val isProtected: Boolean get() = source == SOURCE_USER || confirmed

    companion object {
        const val SOURCE_USER = "user"
        const val SOURCE_AUTO = "auto"
        const val SOURCE_PACKAGER = "packager"
    }
}

/** `filesDir/live2d_bindings.json` 的完整内容（Android 自己的绑定持久化；鸿蒙用 index.json）。 */
data class BindingState(
    val bindings: Map<String, AvatarBinding> = emptyMap(),
    val dismissed: Set<String> = emptySet(),
)

data class MergeResult(val state: BindingState, val mergedCount: Int)

data class AutoMatchResult(val state: BindingState, val autoBound: List<String>)

/**
 * 绑定表的读写 / 合并 / 自动匹配 / 用户操作（纯 Kotlin + org.json，JVM 可测）。
 *
 * 两个文件，职责分开：
 *  - **App 自己的** `<filesDir>/live2d_bindings.json`：唯一可写位置，保存 user / auto / packager 三种来源的
 *    当前绑定和 `dismissed`（用户拒绝/解除过的卡）。Android 没有 `files/cards/index.json`，所以不复刻
 *    鸿蒙的 `index.avatarBinding` 位置。
 *  - **打包器/用户写的** `<库根>/bindings.json`：**只读**，每次 sync 读入后按 [mergeState] 合并进 App 自己的文件。
 *
 * 合并规则（对齐鸿蒙 `mergeAvatarBindings`）：
 *  - 已有 `source=user` 或 `confirmed=true` 的绑定绝不覆盖；
 *  - 被用户拒绝过的卡（`dismissed`）跳过一切外来绑定；
 *  - 外来绑定模型不在当前扫描结果里 → 不采用（避免悬空）；
 *  - 外来 `source=user` → user（confirmed=true，清除该卡 dismissed 由读取时的一致性保证）；
 *    其它来源一律归一成 packager、confirmed=false（未确认、待用户确认）；
 *  - App 自己文件里过期的未确认 auto/packager 绑定（模型已不在库里）在合并时清理；受保护的 user/confirmed 保留
 *    （模型缺失时不会加载，重新放入模型后恢复；UI 会标出「绑定的模型不在库中」）。
 *
 * 文件结构（App 自己的）：
 * ```json
 * { "version": 1,
 *   "bindings": { "hk416": { "modelId": "hk416_full", "live2d": "hk416_full", "source": "user",
 *                           "confirmed": true, "boundAt": "2026-…Z", "basis": ["user"], "confidence": "high" } },
 *   "dismissed": ["other_card"] }
 * }
 * ```
 */
object Live2DBindings {

    const val APP_FILE: String = "live2d_bindings.json"
    const val PACKAGER_FILE: String = Live2DLibrary.PACKAGER_BINDINGS
    const val MAX_JSON_BYTES: Long = 512L * 1024

    fun appFile(filesDir: File): File = File(filesDir, APP_FILE)

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    /**
     * 读 App 自己的绑定文件（永不抛）。缺失 → 空；坏 JSON / 非对象 / 超大 → 空 + 日志。
     * 非法 cardId/modelId 的条目跳过并写日志；`source=user` 强制 `confirmed=true`。
     */
    fun readApp(filesDir: File, log: (String) -> Unit = {}): BindingState {
        val file = appFile(filesDir)
        if (!file.exists()) return BindingState()
        val text = try {
            AtomicText.read(file, MAX_JSON_BYTES)
        } catch (t: Throwable) {
            log("绑定文件读取失败（按空绑定继续）：${t.message}")
            return BindingState()
        }
        if (text.isBlank()) {
            log("绑定文件为空（按空绑定继续）")
            return BindingState()
        }
        val root = try {
            JSONObject(text)
        } catch (t: Throwable) {
            log("绑定文件解析失败（按空绑定继续）：${t.message}")
            return BindingState()
        }
        val bindings = LinkedHashMap<String, AvatarBinding>()
        val bindingsObj = root.optJSONObject("bindings")
        if (bindingsObj == null && root.has("bindings") && !root.isNull("bindings")) {
            log("绑定文件的 bindings 不是对象（按空绑定继续）")
        }
        if (bindingsObj != null) {
            for (key in bindingsObj.keys()) {
                val cardId = key.trim()
                if (cardId.isEmpty()) {
                    log("跳过绑定：cardId 为空")
                    continue
                }
                val e = bindingsObj.optJSONObject(key)
                if (e == null) {
                    log("跳过绑定 $cardId：条目不是对象")
                    continue
                }
                val modelId = modelIdOf(e)
                if (modelId == null) {
                    log("跳过绑定 $cardId：modelId 缺失或不合法")
                    continue
                }
                val sourceRaw = (e.opt("source") as? String)?.trim().orEmpty()
                val source = when (sourceRaw) {
                    AvatarBinding.SOURCE_USER -> AvatarBinding.SOURCE_USER
                    AvatarBinding.SOURCE_AUTO -> AvatarBinding.SOURCE_AUTO
                    AvatarBinding.SOURCE_PACKAGER -> AvatarBinding.SOURCE_PACKAGER
                    else -> AvatarBinding.SOURCE_PACKAGER
                }
                val confirmed = source == AvatarBinding.SOURCE_USER || (e.opt("confirmed") as? Boolean ?: false)
                bindings[cardId] = AvatarBinding(
                    modelId = modelId,
                    source = source,
                    confirmed = confirmed,
                    boundAt = (e.opt("boundAt") as? String)?.trim().orEmpty(),
                    basis = stringList(e.opt("basis")),
                    confidence = normalizeConfidence(e.opt("confidence")),
                )
            }
        }
        val dismissed = LinkedHashSet<String>()
        (root.opt("dismissed") as? JSONArray)?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = (arr.opt(i) as? String)?.trim().orEmpty()
                if (s.isNotEmpty()) dismissed += s
            }
        }
        reconcile(bindings, dismissed)
        return BindingState(bindings, dismissed)
    }

    /**
     * 读打包器/用户写的 `<live2dRoot>/bindings.json`（**只读，永不写**）。缺失/坏 JSON → 空 + 日志。
     * 兼容 `live2d` 字段别名；缺省 confidence=high、basis=["bindings.json"]；`source=user` 视为已确认。
     */
    fun readPackager(live2dRoot: File, log: (String) -> Unit = {}): Map<String, AvatarBinding> {
        val out = LinkedHashMap<String, AvatarBinding>()
        val file = File(live2dRoot, PACKAGER_FILE)
        if (!file.exists()) return out
        val text = try {
            AtomicText.read(file, MAX_JSON_BYTES)
        } catch (t: Throwable) {
            log("bindings.json 读取失败（忽略）：${t.message}")
            return out
        }
        if (text.isBlank()) {
            log("bindings.json 为空（忽略）")
            return out
        }
        val root = try {
            JSONObject(text)
        } catch (t: Throwable) {
            log("bindings.json 解析失败（忽略）：${t.message}")
            return out
        }
        val obj = root.optJSONObject("bindings")
        if (obj == null) {
            log("bindings.json 缺少 bindings 对象（忽略）")
            return out
        }
        for (key in obj.keys()) {
            val cardId = key.trim()
            if (cardId.isEmpty()) continue
            val e = obj.optJSONObject(key) ?: continue
            val modelId = modelIdOf(e)
            if (modelId == null) {
                log("bindings.json 跳过 $cardId：modelId 缺失或不合法")
                continue
            }
            val rawSource = (e.opt("source") as? String)?.trim().orEmpty()
            val source = if (rawSource == AvatarBinding.SOURCE_USER) {
                AvatarBinding.SOURCE_USER
            } else {
                AvatarBinding.SOURCE_PACKAGER
            }
            val confirmed = source == AvatarBinding.SOURCE_USER || (e.opt("confirmed") as? Boolean ?: false)
            val confidence = (e.opt("confidence") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "high"
            val basis = if (e.has("basis")) stringList(e.opt("basis")) else listOf("bindings.json")
            out[cardId] = AvatarBinding(
                modelId = modelId,
                source = source,
                confirmed = confirmed,
                boundAt = (e.opt("boundAt") as? String)?.trim().orEmpty(),
                basis = basis,
                confidence = confidence,
            )
        }
        return out
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    /**
     * 原子写 App 自己的绑定文件（临时文件 + fsync + 替换 + 回读校验）。
     * 写失败返回 false 并写日志，调用方必须如实提示、不能更新 UI 为成功。
     */
    fun writeApp(filesDir: File, state: BindingState, log: (String) -> Unit = {}): Boolean {
        if (!filesDir.isDirectory) {
            log("绑定文件写入失败：filesDir 不是目录")
            return false
        }
        val root = JSONObject()
        root.put("version", 1)
        val bindingsObj = JSONObject()
        for (cardId in state.bindings.keys.sorted()) {
            val b = state.bindings[cardId] ?: continue
            val e = JSONObject()
            e.put("modelId", b.modelId)
            e.put("live2d", b.modelId)
            e.put("source", b.source)
            e.put("confirmed", b.confirmed)
            e.put("boundAt", b.boundAt)
            e.put("basis", JSONArray().also { arr -> b.basis.forEach { arr.put(it) } })
            b.confidence?.takeIf { it.isNotBlank() }?.let { e.put("confidence", it) }
            bindingsObj.put(cardId, e)
        }
        root.put("bindings", bindingsObj)
        root.put("dismissed", JSONArray().also { arr -> state.dismissed.sorted().forEach { arr.put(it) } })
        val ok = AtomicText.write(appFile(filesDir), root.toString() + "\n")
        if (!ok) log("绑定文件写入失败：${appFile(filesDir).path}")
        return ok
    }

    // ------------------------------------------------------------------
    // 合并 / 自动匹配
    // ------------------------------------------------------------------

    /**
     * 把只读的 packager 绑定合并进 App 状态。返回的新状态里：
     *  - 受保护的已有绑定（user / confirmed）原样保留；
     *  - dismissed 的卡跳过外来绑定；
     *  - 模型不在 [models] 里的外来绑定不采用；过期的未确认本地绑定被清理；
     *  - 外来 user → user/confirmed；其它 → packager/未确认，boundAt 缺失时补 [nowIso]。
     * [MergeResult.mergedCount] = 实际写入/更新的外来绑定条数。
     */
    fun mergeState(
        existing: BindingState,
        packager: Map<String, AvatarBinding>,
        models: List<Live2DModelInfo>,
        nowIso: String = Instant.now().toString(),
    ): MergeResult {
        val modelIds = models.map { it.modelId }.toSet()
        val dismissed = LinkedHashSet(existing.dismissed)
        val bindings = LinkedHashMap<String, AvatarBinding>()
        // 0) 先理顺已有状态：有受保护绑定的卡不算 dismissed；dismissed 卡上的未确认绑定清掉
        for ((cardId, b) in existing.bindings) {
            if (cardId in dismissed) {
                if (b.isProtected) dismissed.remove(cardId) else continue
            }
            // 外来只读来源不落进本地已确认状态；已有未确认绑定若模型已不在库里 → 清理（悬空）
            if (b.isProtected || b.modelId in modelIds) bindings[cardId] = b
        }
        var mergedCount = 0
        for (cardIdRaw in packager.keys.sorted()) {
            val cardId = cardIdRaw.trim()
            if (cardId.isEmpty()) continue
            val incRaw = packager[cardIdRaw] ?: continue
            if (cardId in dismissed) continue
            if (!VirtualLive2D.isSafeModelId(incRaw.modelId) || incRaw.modelId !in modelIds) continue
            val cur = bindings[cardId]
            if (cur != null && cur.isProtected) continue
            val normalizedSource = if (incRaw.source == AvatarBinding.SOURCE_USER) {
                AvatarBinding.SOURCE_USER
            } else {
                AvatarBinding.SOURCE_PACKAGER
            }
            val normalizedModelId = incRaw.modelId.trim()
            // 外来 boundAt 为空时：若已有同来源、同模型的绑定，保留其时间戳（重复 sync 不抖动、计数幂等），
            // 否则补当前时间。与鸿蒙「每次补 now」略有差异，见 docs/LIVE2D_LIBRARY_AND_BINDINGS.md。
            val boundAt = incRaw.boundAt.trim().ifEmpty {
                cur?.takeIf { it.source == normalizedSource && it.modelId == normalizedModelId }
                    ?.boundAt?.takeIf { it.isNotBlank() } ?: nowIso
            }
            val inc = incRaw.copy(
                modelId = normalizedModelId,
                source = normalizedSource,
                confirmed = incRaw.source == AvatarBinding.SOURCE_USER,
                boundAt = boundAt,
            )
            if (cur != inc) {
                bindings[cardId] = inc
                mergedCount++
            }
        }
        return MergeResult(BindingState(bindings, dismissed), mergedCount)
    }

    /**
     * 自动匹配（只在 merged 状态上追加 auto 绑定，不动已有绑定）：
     * 条件：卡有 live2dHint + 无内嵌 live2d + 未 dismissed + 当前无绑定 + [Live2DLibrary.bestAutoBind] 非空。
     * 写入 source=auto、confirmed=false，等待用户在模型库页确认或解除。
     */
    fun autoMatchState(
        state: BindingState,
        cards: List<CardStore.Card>,
        models: List<Live2DModelInfo>,
        nowIso: String = Instant.now().toString(),
    ): AutoMatchResult {
        if (models.isEmpty()) return AutoMatchResult(state, emptyList())
        val bindings = LinkedHashMap(state.bindings)
        val autoBound = ArrayList<String>()
        for (card in cards.sortedBy { it.id }) {
            if (!card.live2dEntry.isNullOrBlank()) continue
            if (card.id in state.dismissed) continue
            if (bindings.containsKey(card.id)) continue
            val hint = Live2dHint.parse(card.live2dHint)
            if (!hint.present) continue
            val matches = Live2DLibrary.matchCard(card.id, card.name, hint, models)
            val auto = Live2DLibrary.bestAutoBind(matches) ?: continue
            bindings[card.id] = AvatarBinding(
                modelId = auto.modelId,
                source = AvatarBinding.SOURCE_AUTO,
                confirmed = false,
                boundAt = nowIso,
                basis = auto.basis,
                confidence = auto.confidence,
            )
            autoBound += "${card.id}→${auto.modelId}"
        }
        return AutoMatchResult(state.copy(bindings = bindings), autoBound)
    }

    // ------------------------------------------------------------------
    // 用户操作（纯状态变换；落盘由上层负责）
    // ------------------------------------------------------------------

    /** 用户显式绑定：source=user、confirmed=true、清除 dismissed；非法输入原样返回。 */
    fun withUserBinding(
        state: BindingState,
        cardId: String,
        modelId: String,
        nowIso: String = Instant.now().toString(),
        confidence: String = "high",
        basis: List<String> = listOf("user"),
    ): BindingState {
        val cid = cardId.trim()
        val mid = modelId.trim()
        if (cid.isEmpty() || !VirtualLive2D.isSafeModelId(mid)) return state
        val b = AvatarBinding(
            modelId = mid,
            source = AvatarBinding.SOURCE_USER,
            confirmed = true,
            boundAt = nowIso,
            basis = basis.map { it.trim() }.filter { it.isNotEmpty() }.distinct().ifEmpty { listOf("user") },
            confidence = confidence.trim().ifEmpty { null },
        )
        return state.copy(
            bindings = LinkedHashMap(state.bindings).also { it[cid] = b },
            dismissed = state.dismissed - cid,
        )
    }

    /**
     * 用户「确认」一个 auto/packager 绑定：升级为 source=user、confirmed=true，保留原有依据并追加
     * `user` / `confirmed`，清除 dismissed。没有绑定 / 已确认 / 非法 cardId → 原样返回。
     */
    fun withConfirmedBinding(
        state: BindingState,
        cardId: String,
        nowIso: String = Instant.now().toString(),
    ): BindingState {
        val cid = cardId.trim()
        if (cid.isEmpty()) return state
        val b = state.bindings[cid] ?: return state
        if (b.source == AvatarBinding.SOURCE_USER && b.confirmed && cid !in state.dismissed) return state
        val confirmed = b.copy(
            source = AvatarBinding.SOURCE_USER,
            confirmed = true,
            boundAt = nowIso.trim().ifEmpty { b.boundAt },
            basis = (b.basis + listOf("user", "confirmed")).distinct(),
            confidence = b.confidence,
        )
        return state.copy(
            bindings = LinkedHashMap(state.bindings).also { it[cid] = confirmed },
            dismissed = state.dismissed - cid,
        )
    }

    /** 「暂不绑定」/「解除绑定」：删除绑定 + 记入 dismissed（之后不再 auto/packager）；非法输入原样返回。 */
    fun withDeclinedBinding(state: BindingState, cardId: String): BindingState {
        val cid = cardId.trim()
        if (cid.isEmpty()) return state
        return state.copy(
            bindings = LinkedHashMap(state.bindings).also { it.remove(cid) },
            dismissed = state.dismissed + cid,
        )
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun reconcile(bindings: MutableMap<String, AvatarBinding>, dismissed: MutableSet<String>) {
        for (cardId in dismissed.toList()) {
            val b = bindings[cardId]
            if (b == null) continue
            if (b.isProtected) dismissed.remove(cardId) else bindings.remove(cardId)
        }
    }

    private fun modelIdOf(e: JSONObject): String? {
        val a = (e.opt("modelId") as? String)?.trim().orEmpty()
        val b = (e.opt("live2d") as? String)?.trim().orEmpty()
        val id = a.ifEmpty { b }
        return id.takeIf { VirtualLive2D.isSafeModelId(it) }
    }

    private fun stringList(value: Any?): List<String> {
        if (value !is JSONArray) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until value.length()) {
            val s = (value.opt(i) as? String)?.trim().orEmpty()
            if (s.isNotEmpty() && s !in out) out += s
        }
        return out
    }

    private fun normalizeConfidence(value: Any?): String? =
        (value as? String)?.trim()?.takeIf { it in setOf("high", "medium", "low") }
}
