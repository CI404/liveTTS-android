package com.livetts.android.core.cloud

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 联网智能（CloudTools）进程级单例：持有 [CloudToolsCore]，供设置页 / ConversationController / CloudLlmEngine 使用。
 * Application 启动时调用 [init]（读配置 + 判定地区，不联网）。
 */
object CloudTools : CloudToolRuntime {
    private const val TAG = "LivettsCloudTools"

    @Volatile
    private var core: CloudToolsCore? = null

    fun init(context: Context) {
        if (core != null) return
        synchronized(this) {
            if (core != null) return
            val app = context.applicationContext
            val c = CloudToolsCore(
                store = CloudToolsConfigStore(File(app.filesDir, CLOUD_TOOLS_FILE_NAME)),
                gate = { InferenceMode.isCloud(app) },
                http = JavaToolHttpClient(),
                diag = { msg -> Log.i(TAG, msg) },
            )
            c.init()
            core = c
        }
    }

    /** 重新读配置并重新判定地区（下次初始化语义；设置页打开时也可调用）。 */
    fun reload() {
        core?.init()
    }

    /** 单测安装注入的 core（不用于生产 UI）。 */
    internal fun installForTest(c: CloudToolsCore?) {
        core = c
    }

    private fun c(): CloudToolsCore? = core

    // ---- CloudToolRuntime ----

    override val enabled: Boolean
        get() = core?.enabled == true

    override fun isToolEnabled(toolId: String): Boolean = core?.isToolEnabled(toolId) == true

    override fun enabledToolNames(): Set<String> = core?.enabledToolNames() ?: emptySet()

    override fun executeToolCall(toolId: String, argsJson: String): CloudToolChatResult? =
        core?.executeToolCall(toolId, argsJson)

    override fun prepareLlmContext(text: String): CloudToolLlmContext? = core?.prepareLlmContext(text)

    // ---- 只读查询（给设置页/预览） ----

    fun isLoaded(): Boolean = core?.isLoaded() == true

    fun isConfiguredEnabled(): Boolean = core?.isConfiguredEnabled() == true

    fun isPrivacyAccepted(): Boolean = core?.isPrivacyAccepted() == true

    fun currentConfig(): CloudToolsConfig = core?.currentConfig() ?: CloudToolsConfig()

    fun myCity(): String = core?.myCity() ?: ""

    fun isToolConfigured(toolId: String): Boolean = core?.isToolConfigured(toolId) == true

    fun detectedRegion(): RegionInfo = core?.detectedRegion() ?: RegionInfo.default()

    fun regionLabel(): String = core?.regionLabel() ?: RegionInfo.default().label()

    fun sourcePref(): String = core?.sourcePref() ?: SOURCE_PREF_AUTO

    fun sourcePrefLabel(): String = core?.sourcePrefLabel() ?: sourcePrefLabel(SOURCE_PREF_AUTO)

    fun setSourcePref(pref: String): Boolean = core?.setSourcePref(pref) == true

    fun isOverseasPreferred(): Boolean = core?.isOverseasPreferred() == true

    fun qweatherHost(): String = core?.qweatherHost() ?: ""

    fun hasQweatherKey(): Boolean = core?.hasQweatherKey() == true

    fun hasAmapKey(): Boolean = core?.hasAmapKey() == true

    fun qweatherConfigured(): Boolean = core?.qweatherConfigured() == true

    fun amapConfigured(): Boolean = core?.amapConfigured() == true

    // ---- 设置写入（立即持久化） ----

    fun acceptPrivacyAndEnable(): Boolean = core?.acceptPrivacyAndEnable() == true

    fun acceptPrivacy(): Boolean = core?.acceptPrivacy() == true

    fun setEnabled(on: Boolean): Boolean = core?.setEnabled(on) == true

    fun setToolEnabled(toolId: String, on: Boolean): Boolean = core?.setToolEnabled(toolId, on) == true

    fun setCity(raw: String): String = core?.setCity(raw) ?: "联网智能未初始化"

    fun clearCity(): Boolean = core?.clearCity() == true

    fun setQweatherConfig(hostRaw: String, keyRaw: String): String =
        core?.setQweatherConfig(hostRaw, keyRaw) ?: "联网智能未初始化"

    fun clearQweather(): Boolean = core?.clearQweather() == true

    fun setAmapKey(keyRaw: String): String = core?.setAmapKey(keyRaw) ?: "联网智能未初始化"

    fun clearAmap(): Boolean = core?.clearAmap() == true
}
