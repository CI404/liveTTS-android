package com.livetts.android.core.compliance

import java.io.File

/** 应用根界面路由：隐私闸门 → 首次引导 → 主界面。 */
enum class AppRoute { GATE, ONBOARDING, MAIN }

/** 隐私闸门的两态：提同意 / 已拒绝（只留退出）。 */
enum class GateStage { PROMPT, DECLINED }

/** 最近一次实际产出回复的引擎（用于常驻 AI 标识诚实切换）。 */
enum class ReplyEngine { LOCAL, CLOUD }

/**
 * 隐私闸门 / 首次引导 / AI 常驻标识的**纯函数**状态机。
 *
 * 单独抽出来是为了能在 JVM 单测里钉死：
 *  - 未同意（含旧版本同意）→ 闸门；
 *  - 已同意但没见过首次引导 → 首次引导；
 *  - 已同意且见过引导（或本次会话已放行）→ 主界面；
 *  - 「暂不同意」→ 第二态（没有进入主界面的路径，除非用户「重新阅读」后再同意）；
 *  - 常驻 AI 标识按「当前模式 + 实际产出回复的引擎」选文案。
 */
object ComplianceGate {

    const val TITLE: String = "隐私保护提示"
    const val DECLINED_TITLE: String = "无法继续使用"
    const val DECLINED_MESSAGE: String = "未同意隐私政策无法使用本应用。"
    const val AGREE_LABEL: String = "同意并继续"
    const val DECLINE_LABEL: String = "暂不同意"
    const val EXIT_LABEL: String = "退出应用"
    const val REOPEN_LABEL: String = "重新阅读隐私提示"
    const val CONTINUE_LABEL: String = "继续"
    const val SKIP_LABEL: String = "跳过"
    const val ENTER_LABEL: String = "进入应用"

    /**
     * 根路由判定。
     *
     * 磁盘状态是唯一长期依据；`*InSession` 是本次进程的兜底标记——写盘失败时
     * （磁盘满/只读）如果只看磁盘，Activity 重建/重组会把用户永远留在闸门或引导里。
     * 所以用户点过同意 / 看完引导后，即使写盘失败本次也放行；下次冷启动若磁盘仍没有
     * 标记，会再弹一次（可接受，且不会死循环）。
     */
    fun route(
        isAgreedOnDisk: Boolean,
        agreedInSession: Boolean,
        onboardingSeenOnDisk: Boolean,
        onboardingSeenInSession: Boolean,
    ): AppRoute = when {
        !(isAgreedOnDisk || agreedInSession) -> AppRoute.GATE
        !(onboardingSeenOnDisk || onboardingSeenInSession) -> AppRoute.ONBOARDING
        else -> AppRoute.MAIN
    }

    /** 点击「暂不同意」→ 第二态；已在该态时保持不变。 */
    fun onDecline(stage: GateStage): GateStage = GateStage.DECLINED

    /** 第二态点「重新阅读隐私提示」→ 回到提同意态。 */
    fun onReopen(stage: GateStage): GateStage = GateStage.PROMPT

    /** 用户点了「同意并继续」：写盘结果不影响**本次**放行（与鸿蒙语义一致）。 */
    fun sessionContinuesAfterAgree(writeOk: Boolean): Boolean = true

    /**
     * 常驻 AI 标识文案。
     *
     * @param isCloudMode 当前推理方式是否为云端模式（读 `inference_mode.txt`）
     * @param lastReplyEngine 最近一次实际产出回复的引擎；null = 还没有回复
     *
     * 规则：
     *  - 本地模式 → 永远 [PrivacyConsent.AI_LABEL]（本机模型 / 内置短句）；
     *  - 云端模式 + 还没有回复 → [PrivacyConsent.AI_LABEL_CLOUD]（不能等回复后才标）；
     *  - 云端模式 + 最近一次是云端回复 → [PrivacyConsent.AI_LABEL_CLOUD]；
     *  - 云端模式 + 最近一次本地产出（云端失败回落/本地直答）→ [PrivacyConsent.AI_LABEL]，
     *    不能把本机产生的回复标成云端生成。
     */
    fun aiLabelFor(isCloudMode: Boolean, lastReplyEngine: ReplyEngine?): String = when {
        !isCloudMode -> PrivacyConsent.AI_LABEL
        lastReplyEngine == ReplyEngine.LOCAL -> PrivacyConsent.AI_LABEL
        else -> PrivacyConsent.AI_LABEL_CLOUD
    }
}

/**
 * 本进程内的会话兜底标记（只活到进程结束，不落盘）。
 *
 * 只有 MainActivity 在用户真的点了「同意并继续」/「看完引导」后写入，
 * 用来保证写盘失败时本次会话照常进入、Activity 重建也不会再次弹窗。
 */
object ComplianceSession {
    @Volatile
    var agreedInThisProcess: Boolean = false

    @Volatile
    var onboardingSeenInThisProcess: Boolean = false

    /** 是否已同意（磁盘或本次会话兜底）。 */
    fun isAgreed(filesDir: File): Boolean =
        PrivacyConsent.isAgreed(filesDir) || agreedInThisProcess

    /** 本次是否已看过首次引导（磁盘或本次会话兜底）。 */
    fun isOnboardingSeen(filesDir: File): Boolean =
        PrivacyConsent.isOnboardingSeen(filesDir) || onboardingSeenInThisProcess

    /** 当前应该显示的根路由。 */
    fun route(filesDir: File): AppRoute = ComplianceGate.route(
        isAgreedOnDisk = PrivacyConsent.isAgreed(filesDir),
        agreedInSession = agreedInThisProcess,
        onboardingSeenOnDisk = PrivacyConsent.isOnboardingSeen(filesDir),
        onboardingSeenInSession = onboardingSeenInThisProcess,
    )

    /** 用户点了同意：先无条件立会话标记，再尝试落盘；返回落盘是否成功。 */
    fun onUserAgreed(filesDir: File): Boolean {
        agreedInThisProcess = true
        return PrivacyConsent.agree(filesDir)
    }

    /** 用户看完首次引导（选完/跳过/去导入）：同样先立会话标记，再尝试落盘。 */
    fun onUserFinishedOnboarding(filesDir: File): Boolean {
        onboardingSeenInThisProcess = true
        return PrivacyConsent.markOnboardingSeen(filesDir)
    }
}
