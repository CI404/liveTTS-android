package com.livetts.android

import android.content.Context
import android.util.Log
import com.livetts.android.core.CloudChat
import com.livetts.android.core.SpeechInput
import java.io.File

/**
 * 隐私同意 / 首次引导的**唯一**落盘约定（Android 对齐鸿蒙 `services/PrivacyConsent.ets`）。
 *
 * 存储（全部在应用私有 `filesDir`，与鸿蒙同名同格式，便于对照排查）：
 *
 * | 文件 | 内容 | 语义 |
 * |---|---|---|
 * | `privacy_agreed.txt` | 政策版本号，如 `3` | 存在且**版本匹配**才算已同意 |
 * | `onboarding_seen.txt` | `1` | 首次引导（欢迎 → 隐私提示 → 运行方式）已完成 |
 *
 * 运行方式的选择（`inference_mode.txt`）由 [ModeSettings] 管理，本对象只在撤回同意时
 * 把它重置为 `local`。
 *
 * 失败方向（与鸿蒙一致，全部朝「更合规」的方向失败）：
 *  - [isAgreed] 读盘失败 / 文件缺失 / 版本不匹配 → **false**（宁可再问一次，不放行云端）；
 *  - [isOnboardingDone] 读盘失败 → **false**（宁可再引导一次）。
 *
 * 注意：本对象不单独决定「本地功能」是否可用 —— Android 的语义是「未同意也可仅使用
 * 本地模式」，云端能力（云端对话、联网工具、在线语音识别）才由 [isAgreed] 门控。
 */
internal object PrivacyConsent {
    /** 当前隐私政策文案版本；与鸿蒙 `PrivacyConsent.POLICY_VERSION` 保持一致（= "3"，政策 v2.1）。 */
    const val POLICY_VERSION: String = "3"

    const val AGREED_FILE: String = "privacy_agreed.txt"
    const val ONBOARDING_FILE: String = "onboarding_seen.txt"

    private const val TAG: String = "LivettsPrivacy"

    /** 纯 JVM 单测里 android.util.Log 是未实现的桩；日志失败绝不能影响业务逻辑。 */
    private fun plog(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun agreedFile(ctx: Context): File = File(ctx.filesDir, AGREED_FILE)
    private fun onboardingFile(ctx: Context): File = File(ctx.filesDir, ONBOARDING_FILE)

    /** 已落盘的同意版本号（原样 trim）；不存在 / 读失败 / 空 → 空串。 */
    fun agreedVersion(ctx: Context): String = readSmall(agreedFile(ctx)).trim()

    /** 是否已同意**当前**版本：文件存在、内容非空且与 [POLICY_VERSION] 完全一致。 */
    fun isAgreed(ctx: Context): Boolean {
        val v = agreedVersion(ctx)
        return v.isNotEmpty() && v == POLICY_VERSION
    }

    /**
     * 是否「同意过旧版本、但当前版本还没同意」。
     *
     * 用于政策实质变更（版本号 +1）后的重新确认：与「从未同意 / 已撤回」（文件不存在）
     * 区分开 —— 前者需要重新弹同意提示，后者按「仅本地模式」继续使用、不反复打扰。
     */
    fun needsReconsent(ctx: Context): Boolean {
        val v = agreedVersion(ctx)
        return v.isNotEmpty() && v != POLICY_VERSION
    }

    /** 记录同意（写入当前版本号）。返回是否写盘成功。 */
    fun agree(ctx: Context): Boolean {
        val ok = writeSmall(agreedFile(ctx), POLICY_VERSION)
        plog("agree version=$POLICY_VERSION persisted=$ok")
        return ok
    }

    /** 首次引导是否已完成（`onboarding_seen.txt` 存在且非空）。 */
    fun isOnboardingDone(ctx: Context): Boolean = readSmall(onboardingFile(ctx)).trim().isNotEmpty()

    /** 记录首次引导已完成。 */
    fun markOnboardingDone(ctx: Context): Boolean {
        val ok = writeSmall(onboardingFile(ctx), "1")
        plog("onboarding seen persisted=$ok")
        return ok
    }

    /**
     * 在隐私提示里选「暂不同意，仅使用本地模式」。
     *
     * 不写同意标记；如果磁盘上还留着旧版本的同意记录（政策升级后拒绝重新同意），
     * 一并删除 —— 否则下次启动 [needsReconsent] 仍为 true 会再次强制弹出。
     */
    fun decline(ctx: Context): Boolean {
        val f = agreedFile(ctx)
        return try {
            if (f.exists()) f.delete() else true
        } catch (e: Exception) {
            plog("decline: delete $AGREED_FILE failed: ${e.message}")
            false
        }
    }

    /** [withdraw] 的结果，供 UI 如实提示哪几项已降级。 */
    data class WithdrawResult(
        val consentCleared: Boolean,
        val cloudDisabled: Boolean,
        val onlineAsrDisabled: Boolean,
    )

    /**
     * 撤回隐私同意（设置 → 隐私与协议 → 撤回同意）。
     *
     * 撤回后立即降级（全部是运行时动作，不删用户数据）：
     *  1. 删除同意标记（云端门控 [isAgreed] 立即为 false，所有调用方都必须据此拦截）；
     *  2. 云端对话：正在进行的请求停止，切回本地模式（`CloudChat.useLocal`，**保留**已加密保存的
     *     云端配置，重新同意后可在「模式设置」再次启用）；把运行方式记录重置为 `local`；
     *  3. 在线语音识别：强制「仅离线」并清除在线识别授权（`SpeechInput.setAllowOnline(false)`）。
     *
     * 可能触达 Keystore / 加密存储（`useLocal`），**调用方应在 IO 线程调用**。
     */
    fun withdraw(ctx: Context): WithdrawResult {
        val f = agreedFile(ctx)
        val cleared = try {
            if (f.exists()) f.delete() else true
        } catch (e: Exception) {
            plog("withdraw: delete $AGREED_FILE failed: ${e.message}")
            false
        }
        if (CloudChat.enabled) {
            runCatching { CloudChat.stop() }
            runCatching { CloudChat.useLocal(ctx) }
                .onFailure { plog("withdraw: CloudChat.useLocal failed: ${it.message}") }
        }
        val cloudDisabled = !CloudChat.enabled
        runCatching { ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL) }
            .onFailure { plog("withdraw: reset inference mode failed: ${it.message}") }
        val asr = runCatching {
            // 两个 setter 各自兜底：偏好先落盘、日志在 setter 末尾（纯 JVM 单测里日志桩会抛），
            // 不能因为日志失败把「已切仅离线」误报成失败。
            runCatching { SpeechInput.setOfflineOnly(ctx, true) }
            runCatching { SpeechInput.setAllowOnline(ctx, false) }
            true
        }.getOrDefault(false)
        plog("withdraw: cleared=$cleared cloudDisabled=$cloudDisabled asrOffline=$asr")
        return WithdrawResult(cleared, cloudDisabled, asr)
    }

    /**
     * 调试用（仅 debuggable 构建的 `livetts.debug.gate reset` 调用）：清掉同意 / 引导 / 运行方式
     * 记录，模拟「全新安装后的首次启动」。不删除云端配置、角色卡、模型等用户数据。
     */
    fun resetForDebug(ctx: Context) {
        runCatching { agreedFile(ctx).delete() }
        runCatching { onboardingFile(ctx).delete() }
        runCatching { ModeSettings.clearChoice(ctx) }
        plog("debug reset: consent/onboarding/mode cleared")
    }

    // ---- 小文本读写（仅本对象自己写的几字节标记文件；读失败一律返回空串） ----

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
}
