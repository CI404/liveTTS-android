package com.livetts.android.core.live2d

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor

/**
 * 角色卡 v3 的 `contents.live2dHint`（LCARD_FORMAT §4.5）。
 *
 * 只是「这张卡长什么样」的元信息，**不包含任何模型文件路径**。字段全部可选：
 *  - [names]：别名（中/日/英），去空白、过滤空串、去重保序；
 *  - [motionGroups]：动作组名，同样规整；
 *  - [paramSig]：参数指纹 `sha1:…`（与模型库里 `models.json` / `*.cdi3.json` 算出的值比较）；
 *  - [textureCount]：贴图张数提示；非数字 / 非正数 / 非有限值一律按 0；
 *  - [preferredModelId]：打包器推荐的模型目录名。
 *
 * 任一字段非空才 [present]。坏 JSON / 非对象 / 非数组字段都按「该字段为空」容错，不抛异常。
 * 与鸿蒙 `CardManager.hintFromRaw` 的语义一致；Android 在 [com.livetts.android.core.CardStore.Card]
 * 上通过便捷属性读取，不改变 manifest 的解析/落盘语义。
 */
data class Live2dHint(
    val names: List<String> = emptyList(),
    val motionGroups: List<String> = emptyList(),
    val paramSig: String = "",
    val textureCount: Int = 0,
    val preferredModelId: String = "",
) {
    val present: Boolean
        get() = names.isNotEmpty() || motionGroups.isNotEmpty() || paramSig.isNotEmpty() ||
            textureCount > 0 || preferredModelId.isNotEmpty()

    companion object {
        val EMPTY = Live2dHint()

        fun parse(raw: String?): Live2dHint {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return EMPTY
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: return EMPTY
            return fromJson(obj)
        }

        fun fromJson(raw: JSONObject?): Live2dHint {
            if (raw == null) return EMPTY
            val names = stringList(raw.opt("names"))
            val groups = stringList(raw.opt("motionGroups"))
            val sig = (raw.opt("paramSig") as? String)?.trim().orEmpty()
            val preferred = (raw.opt("preferredModelId") as? String)?.trim().orEmpty()
            val textureCount = when (val v = raw.opt("textureCount")) {
                is Number -> {
                    val d = v.toDouble()
                    if (d.isFinite() && d > 0.0) {
                        floor(d).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
                    } else {
                        0
                    }
                }
                else -> 0
            }
            return Live2dHint(
                names = names,
                motionGroups = groups,
                paramSig = sig,
                textureCount = textureCount,
                preferredModelId = preferred,
            )
        }

        private fun stringList(value: Any?): List<String> {
            if (value !is JSONArray) return emptyList()
            val out = ArrayList<String>(value.length())
            for (i in 0 until value.length()) {
                val s = (value.opt(i) as? String)?.trim().orEmpty()
                if (s.isNotEmpty() && s !in out) out += s
            }
            return out
        }
    }
}
