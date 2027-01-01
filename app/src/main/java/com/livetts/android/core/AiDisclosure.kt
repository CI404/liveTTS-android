package com.livetts.android.core

import android.content.Context
import android.util.Log
import java.io.File

/**
 * RC04 DS-18：AI 生成内容标识 + 首次朗读语音提示的**唯一**文案与落盘约定。
 *
 * 对齐鸿蒙 `services/PrivacyConsent.ets`（AI_LABEL_CLOUD / AI_VOICE_TEXT / AI_VOICE_SPOKEN /
 * voiceSpokenFor / ai_voice_notice*.txt）与 `pages/Index.ets` 的 `playAiVoiceNoticeOnce`。
 *
 * 落盘文件（全部在应用私有 `filesDir`，与鸿蒙同名同格式，便于对照排查）：
 *
 * | 文件 | 内容 | 语义 |
 * |---|---|---|
 * | `ai_voice_notice.txt` | `1` | 首次 AI 语音提示**已经真正播出** |
 * | `ai_voice_notice_enabled.txt` | `on` / `off` | 用户开关；**文件不存在 = 开**（合规默认开） |
 *
 * 失败方向（与鸿蒙一致，全部朝「更合规」的方向失败）：
 *  - 读 `ai_voice_notice.txt` 失败/缺失 → `false`（宁可再播一次，不可漏播）；
 *  - 读开关失败/缺失 → `true`（默认开；只有明确写了 `off` 才算关）；
 *  - 写「已播过」失败 → 返回 `false`，下次会再播一遍（可接受）。
 *
 * 注意：Android 只有联网（cloud）形态，但默认本地、可选云端，所以常驻标识用通用表述
 * 「内容由人工智能模型生成」，与鸿蒙 cloud 版 `AI_LABEL_CLOUD` 及 Android 法务文本
 * 「对话回复、主动问候与朗读语音均由人工智能模型生成」保持一致。
 */
object AiDisclosure {

    private const val TAG: String = "LivettsAiDisclosure"

    /**
     * 界面常驻的 AI 生成标识（角色页输入坞 / 对话页底部）。
     * 硬要求：同时含「AI」+「生成」，并注明「仅供参考」。
     */
    const val AI_LABEL: String = "AI 生成 · 内容由人工智能模型生成，仅供参考"

    /** 对话气泡内的短标注（中文气泡主行/副行之后单独一行小字，不覆盖正文）。 */
    const val AI_BUBBLE_TAG: String = "AI 生成"

    /** 首次语音提示：界面上同步显示的中文原句（与鸿蒙 `AI_VOICE_TEXT` 一致）。 */
    const val AI_VOICE_TEXT: String = "以下内容由人工智能生成"

    /**
     * 首次语音提示：日语声线真正送进 TTS 的句子（与鸿蒙 `AI_VOICE_SPOKEN` 一致）。
     *
     * 为什么不是直接播中文原句：内置日语 VITS 的 G2P 对未收录汉字是直接跳过的，
     * 「以下内容由人工智能生成」送进去音素为 0 → 一声不出。用全假名同义句
     * （含「エーアイ（AI）」+「せいせい（生成）」）保证日语声线能读出来。
     * 中文声线可用（[com.livetts.android.tts.VoiceCapability.zhVoiceUsable]）时用中文原句。
     */
    const val AI_VOICE_SPOKEN_JA: String =
        "これからながれるないようは、エーアイがせいせいしたものです。"

    const val VOICE_NOTICE_FILE: String = "ai_voice_notice.txt"
    const val VOICE_NOTICE_SWITCH: String = "ai_voice_notice_enabled.txt"
    const val VOICE_NOTICE_ON: String = "on"
    const val VOICE_NOTICE_OFF: String = "off"

    fun aiLabel(): String = AI_LABEL

    /** 首次提示按声线语言选句：中文声线可用 → 中文原句；否则 → 日语假名同义句。 */
    fun voiceSpoken(zhVoiceUsable: Boolean): String =
        if (zhVoiceUsable) AI_VOICE_TEXT else AI_VOICE_SPOKEN_JA

    /** 首次提示是否应播放：开关开（缺省开）且尚未成功播过。 */
    fun shouldPlayVoiceNotice(done: Boolean, enabled: Boolean): Boolean = enabled && !done

    /** 已播过标记（`ai_voice_notice.txt` 内容为 '1'）；读失败/缺失 → false（宁可再播一次）。 */
    fun voiceNoticeDone(ctx: Context): Boolean = readSmall(noticeFile(ctx)).trim() == "1"

    /** 记「已播过」。只在提示真正播出后调用；写失败返回 false（下次会再播一遍，可接受）。 */
    fun markVoiceNoticeDone(ctx: Context): Boolean = writeSmall(noticeFile(ctx), "1")

    /** 提示开关（`ai_voice_notice_enabled.txt`）：只有明确写了 `off` 才算关；缺失/读失败 → 开。 */
    fun isVoiceNoticeEnabled(ctx: Context): Boolean =
        readSmall(switchFile(ctx)).trim().lowercase() != VOICE_NOTICE_OFF

    /** 写开关（`on` / `off`）。返回是否写盘成功。 */
    fun setVoiceNoticeEnabled(ctx: Context, on: Boolean): Boolean =
        writeSmall(switchFile(ctx), if (on) VOICE_NOTICE_ON else VOICE_NOTICE_OFF)

    /**
     * 角色页气泡（WebView 内 `#bubble-text`）追加「AI 生成」小字标签的 JS。
     *
     * - 由 `Live2DSink.bubble` 在 `say(jp, zh)` 之后经 `Live2DController.evalRaw` 注入；
     *   不改 `assets/web/app.js`（不在本任务文件所有权内），对 Live2D / PMX / scene 页同一入口生效。
     * - 幂等：`.bubble-ai` 已存在（PMX 的 `showBubble` 自己会加）就不再新建，只把样式统一成
     *   可读值（`opacity:.85`、11px），不产生重复标签。
     * - 追加在正文（`.bubble-main` / `.bubble-sub`）之后，不影响 B3 的「来自任务跟进」前缀正文。
     * - 异常全部吞掉并返回 `err:`，绝不抛到 WebView 外。
     */
    fun bubbleTagJs(): String =
        "(function(){try{" +
            "var t=document.getElementById('bubble-text');if(!t){return 'no-bubble';}" +
            "var css='margin-top:4px;font-size:11px;line-height:1.25;opacity:.85;letter-spacing:.5px;';" +
            "var e=t.querySelector('.bubble-ai');if(e){e.style.cssText=css;return 'exists';}" +
            "var d=document.createElement('div');d.className='bubble-ai';" +
            "d.textContent='" + AI_BUBBLE_TAG + "';d.style.cssText=css;" +
            "t.appendChild(d);return 'ai-label:added';" +
            "}catch(e){return 'err:'+e;}})()"

    // ---- 底层小文本读写（仅本对象自己写的几字节标记文件；读失败一律返回空串） ----

    private fun noticeFile(ctx: Context): File = File(ctx.filesDir, VOICE_NOTICE_FILE)

    private fun switchFile(ctx: Context): File = File(ctx.filesDir, VOICE_NOTICE_SWITCH)

    private fun readSmall(file: File): String = try {
        if (!file.isFile) "" else file.readText(Charsets.UTF_8)
    } catch (e: Exception) {
        plog("read ${file.name} failed: ${e.message}")
        ""
    }

    private fun writeSmall(file: File, text: String): Boolean = try {
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
        true
    } catch (e: Exception) {
        plog("write ${file.name} failed: ${e.message}")
        false
    }

    /** 纯 JVM 单测里 android.util.Log 是未实现的桩；日志失败绝不能影响业务逻辑。 */
    private fun plog(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }
}
