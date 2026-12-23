package com.livetts.android.core.live2d

import com.livetts.android.core.CardStore
import com.livetts.android.core.live2d.Live2DLibrary.Live2DModelInfo

/**
 * 当前角色卡「有效外观」的解析结果（纯数据）。
 *
 * 优先级（LCARD_FORMAT §4.6）：**卡内嵌 live2d > 绑定模型（存在且在库）> None**。
 *  - [Embedded]：卡自带 live2d 模型，外部绑定即使存在也不生效（UI 应禁用外部选择）；
 *  - [External]：使用绑定模型库里的模型；[pendingConfirmation] = 绑定尚未被用户确认
 *    （auto / packager）。按产品取舍，**未确认绑定也直接加载**，由模型库页标「待确认」并提供确认/解除；
 *  - [None]：没有内嵌、没有绑定、或绑定的模型不在库里 → 回到默认（内置形象 / 空白），不崩。
 */
sealed interface AvatarTarget {
    data class Embedded(val cardId: String, val entry: String) : AvatarTarget
    data class External(
        val modelId: String,
        val entry: String,
        val binding: AvatarBinding,
        val pendingConfirmation: Boolean,
    ) : AvatarTarget
    data object None : AvatarTarget
}

/**
 * 有效外观解析（纯函数）：
 *  - 卡有 [CardStore.Card.live2dEntry] → Embedded（最高优先级，无视绑定）；
 *  - 否则有绑定且绑定的 modelId 在 [models] 里 → External；
 *  - 否则 None（绑定指向的模型不在库 → None，UI 可据此提示「绑定的模型不在库中」）。
 */
fun resolveAvatar(
    card: CardStore.Card?,
    binding: AvatarBinding?,
    models: List<Live2DModelInfo>,
): AvatarTarget {
    if (card == null) return AvatarTarget.None
    val entry = card.live2dEntry
    if (!entry.isNullOrBlank()) return AvatarTarget.Embedded(card.id, entry)
    if (binding == null) return AvatarTarget.None
    val model = models.firstOrNull { it.modelId == binding.modelId } ?: return AvatarTarget.None
    return AvatarTarget.External(
        modelId = model.modelId,
        entry = model.entry,
        binding = binding,
        pendingConfirmation = !binding.confirmed,
    )
}
