package com.livetts.android.core.cloud

import android.content.Context
import android.util.Log
import com.livetts.android.core.ConversationController
import java.io.File

/**
 * 云端对话进程级入口：把 Android 的配置文件 / Keystore / HttpURLConnection 传输 / CloudTools /
 * 当前模式下发给 [CloudLlmEngine]；界面与 ConversationController 只通过这里访问引擎。
 */
object CloudLlm {
    private const val TAG = "LivettsCloud"

    @Volatile
    private var engine: CloudLlmEngine? = null

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context): CloudLlmEngine {
        val app = context.applicationContext
        engine?.let { if (appContext === app) return it }
        synchronized(this) {
            engine?.let { if (appContext === app) return it }
            CloudTools.init(app)
            val e = CloudLlmEngine(
                configStore = CloudLlmConfigStore(File(app.filesDir, CLOUD_LLM_FILE_NAME)),
                keyStore = CloudKeyStore(
                    AndroidKeystoreCipher(),
                    PrefsKeyValueStore(app.getSharedPreferences(CloudKeyStore.PREFS_NAME, Context.MODE_PRIVATE)),
                ),
                transport = HttpUrlConnectionTransport(),
                toolRuntime = CloudTools,
                cloudModeActive = { InferenceMode.isCloud(app) },
                personaProvider = { ConversationController.cloudPersonaPrompt() },
                diag = { msg -> Log.i(TAG, msg) },
            )
            e.init()
            appContext = app
            engine = e
            return e
        }
    }

    fun get(context: Context): CloudLlmEngine = init(context)

    /** 已初始化的引擎（未初始化返回 null；用于 stop 等不想触发初始化的路径）。 */
    fun peek(): CloudLlmEngine? = engine

    /** 对话是否应走云端：联网模式 + 配置完整 + Key + 隐私同意。 */
    fun ready(context: Context): Boolean = init(context).ready()

    fun stop() {
        engine?.stop()
    }
}
