package com.livetts.android.core.compliance

import java.io.File
import java.io.FileOutputStream

/**
 * 隐私同意 / AI 生成标识 / 首次 AI 语音提示 / 首次引导标记的**唯一**落盘约定。
 *
 * 文件名、内容、版本号与鸿蒙 2.0.1 的 `services/PrivacyConsent.ets` 逐字节一致：
 *
 * | 文件（应用私有 filesDir 下） | 内容 | 语义 |
 * |---|---|---|
 * | `privacy_agreed.txt` | 政策版本号，当前为 `2` | 存在且**版本全等**才算已同意 |
 * | `ai_voice_notice.txt` | `1` | 首次 AI 语音提示**已经真的播完** |
 * | `ai_voice_notice_enabled.txt` | `on` / `off` | 语音提示开关；**文件不存在 = 开** |
 * | `onboarding_seen.txt` | `1` | 首次引导已看过（只判断文件是否存在） |
 *
 * 为什么单独一个文件：这些标记都是「跨进程记住状态」，页面与控制器只调这里的方法，
 * 文件名 / 内容 / 版本号只在本文件改一次，不会出现「一边写 1、一边读 true」。
 *
 * 读盘失败一律朝**更合规**的方向失败，而不是朝「更省事」的方向：
 *  - [isAgreed] 读盘异常 → false（宁可再弹一次，也不能在没同意时放行）；
 *  - [voiceNoticeDone] 读盘异常 → false（宁可重复提示，不可漏播）；
 *  - [isVoiceNoticeEnabled] 读盘异常 → true（宁可多播一次提示，不能漏播）；
 *  - [isOnboardingSeen] 读盘异常 → false（宁可再引导一次，不可跳过告知）。
 *
 * 这个 object 故意不依赖 `android.util.Log`：它是纯 Kotlin，可直接在 JVM 单测里跑，
 * 也能注入 [logger] 记录写失败（默认静默）。
 */
object PrivacyConsent {

    /**
     * 当前隐私政策文案版本（对应应用内《隐私政策》v2.0）。
     *
     * 政策正文有**实质**变更（新增/减少收集项、改变处理方式）时才 +1：
     * 2.0 相比 1.0 新增长程记忆 / 角色状态 / 日记 / 主动问候 / 可选联网模式说明，
     * 所以从 '1' 升到 '2'；旧同意不能静默沿用，升级后会重新征求同意。
     */
    const val POLICY_VERSION: String = "2"

    const val AGREED_FILE: String = "privacy_agreed.txt"
    const val VOICE_NOTICE_FILE: String = "ai_voice_notice.txt"
    const val VOICE_NOTICE_SWITCH: String = "ai_voice_notice_enabled.txt"
    const val ONBOARDING_SEEN_FILE: String = "onboarding_seen.txt"

    /**
     * 本地模型 / 本地模式下的界面常驻 AI 生成标识（与鸿蒙 2.0.1 原文一致）。
     * 必须同时含「AI」+「生成」，与文档引用同一句，所以只在这里定义一次。
     */
    const val AI_LABEL: String = "AI 生成 · 内容由本机模型输出，仅供参考"

    /** 云端模型产出回复时（或联网模式尚无回复时）的常驻标识：不能写「本机模型输出」。 */
    const val AI_LABEL_CLOUD: String = "AI 生成 · 内容由人工智能模型生成，仅供参考"

    /** 首次语音提示：屏幕上同步显示的中文原句。 */
    const val AI_VOICE_TEXT: String = "以下内容由人工智能生成"

    /**
     * 首次语音提示：真正送进 TTS 的日语句子（全假名，日语模型 100% 能读）。
     * 含「エーアイ（AI）」与「せいせい（生成）」，对应音频标识要求。
     */
    const val AI_VOICE_SPOKEN: String =
        "これからながれるないようは、エーアイがせいせいしたものです。"

    /**
     * 按当前角色卡语言选首次语音提示的 TTS 文本：
     * `zh` → 中文原句（中文 VITS/G2P 可读）；`ja` / 空串 / 其他 → 日语假名同义句。
     */
    fun voiceSpokenFor(cardLang: String): String =
        if (cardLang == "zh") AI_VOICE_TEXT else AI_VOICE_SPOKEN

    /** 写失败时的日志出口（接线方注入 android.util.Log；不注入就静默）。 */
    @Volatile
    var logger: ((String) -> Unit)? = null

    // ---- 隐私同意 ----

    /**
     * 是否已经同意过当前版本的隐私政策。
     * 三条缺一不可：文件存在 / 内容非空 / 与 [POLICY_VERSION] **完全一致**。
     * 只判断「文件存在」不够——政策改版后旧版本号必须重新取得同意。
     */
    fun isAgreed(filesDir: File): Boolean = readText(agreedFile(filesDir)).trim() == POLICY_VERSION

    /**
     * 记录同意（写当前版本号），返回是否写盘成功。
     *
     * 调用方即使拿到 false 也应放行**本次**使用：写不进去时如果拒绝放行，用户会永久卡在同意页；
     * 代价只是下次冷启动再弹一次，这是可接受的降级（与鸿蒙一致）。
     */
    fun agree(filesDir: File): Boolean = writeText(agreedFile(filesDir), POLICY_VERSION)

    // ---- AI 语音提示（首次播放，可关闭） ----

    /** 首次语音提示是否已经真的播过（只有成功播完才写 `1`）。 */
    fun voiceNoticeDone(filesDir: File): Boolean =
        readText(File(filesDir, VOICE_NOTICE_FILE)).trim() == "1"

    /** 记「已播过」。写入失败不影响本次播放，只是下次会再播一遍（宁可重复不可漏播）。 */
    fun markVoiceNoticeDone(filesDir: File): Boolean =
        writeText(File(filesDir, VOICE_NOTICE_FILE), "1")

    /**
     * 语音提示开关。**文件不存在 = 开**（默认开是合规要求，老用户升级时沙箱里没有这个文件）。
     * 只有明确写了 `off`（忽略大小写/首尾空白）才算关；读盘异常 → 开。
     */
    fun isVoiceNoticeEnabled(filesDir: File): Boolean =
        !readText(File(filesDir, VOICE_NOTICE_SWITCH)).trim().equals("off", ignoreCase = true)

    /** 写开关（`on` / `off`）。返回是否写盘成功；调用方写失败必须如实提示、不能假装成功。 */
    fun setVoiceNoticeEnabled(filesDir: File, enabled: Boolean): Boolean =
        writeText(File(filesDir, VOICE_NOTICE_SWITCH), if (enabled) "on" else "off")

    /**
     * 首次 AI 语音提示的唯一判定（纯函数，供发声层与单测共用）：
     * 已同意 + 尚未真的播过 + 开关开（文件不存在=开；读盘异常=开）。
     * 关闭时不播放、也不写 `ai_voice_notice.txt`；之后重新打开且仍未播过时，下次朗读前会补播。
     */
    fun shouldPlayVoiceNotice(agreed: Boolean, noticeDone: Boolean, enabled: Boolean): Boolean =
        agreed && !noticeDone && enabled

    // ---- 首次引导 ----

    /** 首次引导是否已经看过（只判断 `onboarding_seen.txt` 是否存在；读盘异常 → 未看过）。 */
    fun isOnboardingSeen(filesDir: File): Boolean = try {
        File(filesDir, ONBOARDING_SEEN_FILE).isFile
    } catch (_: Throwable) {
        false
    }

    /**
     * 写「已看过首次引导」。已存在则直接算成功（不覆盖）。
     * 写盘失败时调用方仍应放行本次（内存标记兜底），下次启动若文件依旧不存在会再引导一次。
     */
    fun markOnboardingSeen(filesDir: File): Boolean {
        val f = File(filesDir, ONBOARDING_SEEN_FILE)
        return try {
            if (f.isFile) true else writeText(f, "1")
        } catch (_: Throwable) {
            false
        }
    }

    // ---- 底层读写 ----

    fun agreedFile(filesDir: File): File = File(filesDir, AGREED_FILE)

    /**
     * 读一个小文本文件；目录为空 / 文件不存在 / 不是普通文件 / 读失败一律返回空串。
     * 只用于我们自己写的几字节标记文件，整读进内存没有问题。
     */
    private fun readText(file: File): String {
        return try {
            if (file.parentFile?.path.isNullOrEmpty()) return ""
            if (!file.isFile) return ""
            file.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            logger?.invoke("[privacy] read ${file.name} failed: ${t.javaClass.simpleName}")
            ""
        }
    }

    /**
     * 覆盖写一个小文本文件（UTF-8，无结尾换行，与鸿蒙 writeSync(text) 逐字节一致）。
     * 不自动建目录——filesDir 不存在/不是目录/不可写都算失败，返回 false。
     */
    private fun writeText(file: File, text: String): Boolean {
        val dir = file.parentFile
        if (dir == null || dir.path.isEmpty() || !dir.isDirectory) {
            logger?.invoke("[privacy] write ${file.name} failed: invalid dir")
            return false
        }
        return try {
            FileOutputStream(file, false).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            true
        } catch (t: Throwable) {
            logger?.invoke("[privacy] write ${file.name} failed: ${t.javaClass.simpleName}")
            false
        }
    }
}
