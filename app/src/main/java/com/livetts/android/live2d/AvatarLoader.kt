package com.livetts.android.live2d

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.livetts.android.core.CardStore
import com.livetts.android.core.live2d.AvatarTarget
import com.livetts.android.core.live2d.VirtualLive2D
import com.livetts.android.core.live2d.resolveAvatar
import java.util.concurrent.Executors

/**
 * 角色外观的统一加载入口：**所有**换外观的地方（boot、设置页切卡、debug.card、模型库页绑定/解绑后）
 * 都调 [applyForActive]，不要在别处各写一份 if/else。
 *
 * 流程（在单线程执行器上串行，避免快速切卡时旧的解析结果后到覆盖新模型）：
 *  1. [AvatarLibrary.sync]：扫描库 + 合并只读绑定 + 自动匹配（工作线程，文件 IO 不占主线程）；
 *  2. 取 `CardStore.active` + App 绑定状态，[resolveAvatar] 得到有效外观；
 *  3. Embedded → `reloadModelFromCard`（hint=卡 `viewHint`）；
 *     External → `reloadModelFromExternal`（hint 固定 `full`；模型库不提供取景元数据）；
 *     None → 只有在之前加载过卡内/外置模型时才 `reloadBuiltinModel` 清空（页面初始就是内置状态，
 *     启动时对 None 不重载整页，避免 boot 循环）。
 *
 * 未确认的 auto/packager 绑定按「可用绑定」直接加载（产品取舍见 docs/LIVE2D_LIBRARY_AND_BINDINGS.md），
 * 模型库页标「待确认」并提供确认/解除。日志统一走 [AvatarLog]（tag = LivettsAvatar）。
 */
object AvatarLoader {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livetts-avatar").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /** 当前页面上已经加载/将要加载的外观 key；初始页面是内置空形象。只在执行器线程读写。 */
    private var lastLoadedKey: String = "builtin"

    data class ApplyResult(
        val cardId: String?,
        val cardName: String?,
        val target: AvatarTarget,
        val modelName: String?,
        val hint: String,
        val reloaded: Boolean,
        val reason: String,
        val error: String? = null,
    ) {
        fun summary(): String = "card=${cardId ?: "none"} target=${target.javaClass.simpleName} " +
            "model=${modelName ?: "-"} hint=$hint reloaded=$reloaded reason=$reason" +
            (error?.let { " error=$it" } ?: "")
    }

    /**
     * 按当前 active 卡与绑定状态重新解析并加载外观。可在任意线程调用；实际工作与结果回调
     * 都在内部线程/主线程完成。卡片/绑定解析发生在调用之后，所以调用前刚落盘的绑定一定生效。
     */
    fun applyForActive(
        context: Context,
        controller: Live2DController?,
        reason: String,
        onApplied: ((ApplyResult) -> Unit)? = null,
    ) {
        if (controller == null) {
            AvatarLog.w("load skipped: reason=$reason (Live2D controller not ready)")
            onApplied?.let { cb ->
                main.post {
                    cb(
                        ApplyResult(
                            cardId = null,
                            cardName = null,
                            target = AvatarTarget.None,
                            modelName = null,
                            hint = "full",
                            reloaded = false,
                            reason = reason,
                            error = "Live2D 控制器尚未就绪",
                        ),
                    )
                }
            }
            return
        }
        val app = context.applicationContext
        executor.execute {
            val result = try {
                applyBlocking(app, controller, reason)
            } catch (t: Throwable) {
                AvatarLog.e("load failed: reason=$reason ${t.javaClass.simpleName}: ${t.message}", t)
                ApplyResult(
                    cardId = null,
                    cardName = null,
                    target = AvatarTarget.None,
                    modelName = null,
                    hint = "full",
                    reloaded = false,
                    reason = reason,
                    error = "${t.javaClass.simpleName}: ${t.message}",
                )
            }
            onApplied?.let { cb -> main.post { cb(result) } }
        }
    }

    private fun applyBlocking(app: Context, controller: Live2DController, reason: String): ApplyResult {
        // 场景卡（PMX / glTF / GLB / Spine，见 CardStore.Card.avatarType）由 Live2DView 的
        // scene 页面自己加载，不能把 Live2D 的 reloadModel* / reloadBuiltinModel 打进场景页：
        // 直接跳过且不算失败（binding changed / debug.card 等旁路调用也走这里）。
        val active = CardStore.active(app)
        if (active != null && active.live2dEntry == null && active.avatarType != null) {
            AvatarLog.i(
                "scene card: skip live2d loader (reason=$reason card=${active.id} type=${active.avatarType})",
            )
            return ApplyResult(
                cardId = active.id,
                cardName = active.name,
                target = AvatarTarget.None,
                modelName = null,
                hint = active.viewHint,
                reloaded = false,
                reason = "$reason (scene card: skipped)",
            )
        }
        val sync = AvatarLibrary.sync(app, CardStore.list(app))
        if (!sync.saved) {
            AvatarLog.w("resolve: bindings not persisted (${sync.error}); using on-disk state")
        }
        val card = active
        val binding = card?.let { sync.state.bindings[it.id] }
        val models = sync.models
        val target = resolveAvatar(card, binding, models)
        val modelName = (target as? AvatarTarget.External)?.let { t ->
            models.firstOrNull { it.modelId == t.modelId }?.name ?: t.modelId
        }
        val detail = when {
            card == null -> "no active card"
            target is AvatarTarget.Embedded -> "card-embedded live2d"
            target is AvatarTarget.External ->
                "binding source=${target.binding.source} confirmed=${target.binding.confirmed} " +
                    "pending=${target.pendingConfirmation}"
            binding != null -> "bound model not in library (model=${binding.modelId})"
            else -> "no binding"
        }
        AvatarLog.i(
            "resolve: reason=$reason card=${card?.id ?: "none"} target=${target.javaClass.simpleName} detail=$detail",
        )

        val hint: String
        val key: String
        val reloaded: Boolean
        when (target) {
            is AvatarTarget.Embedded -> {
                val cardId = card?.id ?: target.cardId
                hint = card?.viewHint ?: "auto"
                key = "embedded:$cardId:${target.entry}"
                AvatarLog.i(
                    "load embedded: reason=$reason card=$cardId " +
                        "url=https://livetts.card/$cardId/${target.entry} hint=$hint",
                )
                controller.reloadModelFromCard(cardId, target.entry, hint = hint) { ok ->
                    AvatarLog.i("load embedded result: card=$cardId ok=$ok")
                }
                reloaded = true
            }
            is AvatarTarget.External -> {
                hint = "full"
                key = "external:${target.modelId}:${target.entry}"
                val url = VirtualLive2D.buildUrl(target.modelId, target.entry) ?: "(invalid entry)"
                AvatarLog.i(
                    "load external: reason=$reason card=${card?.id ?: "none"} model=${target.modelId} " +
                        "url=$url hint=$hint pendingConfirmation=${target.pendingConfirmation}",
                )
                controller.reloadModelFromExternal(target.modelId, target.entry, hint = hint) { ok ->
                    AvatarLog.i("load external result: model=${target.modelId} ok=$ok")
                }
                reloaded = true
            }
            AvatarTarget.None -> {
                hint = "full"
                key = "builtin"
                if (lastLoadedKey == "builtin") {
                    reloaded = false
                    AvatarLog.i(
                        "load none: reason=$reason card=${card?.id ?: "none"} keep builtin (already active)",
                    )
                } else {
                    reloaded = true
                    AvatarLog.i(
                        "load none: reason=$reason card=${card?.id ?: "none"} " +
                            "reload page -> builtin (clears previous card/external model)",
                    )
                    controller.reloadBuiltinModel { ok ->
                        AvatarLog.i("load none result: builtin restored ok=$ok")
                    }
                }
            }
        }
        lastLoadedKey = key
        return ApplyResult(
            cardId = card?.id,
            cardName = card?.name,
            target = target,
            modelName = modelName,
            hint = hint,
            reloaded = reloaded,
            reason = reason,
        )
    }

    /** 仅供单测/诊断重置（生产不调用）。 */
    internal fun resetForTest() {
        lastLoadedKey = "builtin"
    }
}
