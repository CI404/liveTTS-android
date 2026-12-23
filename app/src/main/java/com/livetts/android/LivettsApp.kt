package com.livetts.android

import android.app.Application
import android.util.Log
import com.livetts.android.core.cloud.CloudLlm
import com.livetts.android.core.compliance.PrivacyConsent
import com.livetts.android.reminder.ReminderConfig
import com.livetts.android.reminder.ReminderNotifier
import com.livetts.android.reminder.ReminderResync

/**
 * App 入口。当前只有一个职责：把提醒模块接上。
 *
 * 为什么需要这个类（而不是把三行塞进 MainActivity）：
 *  - 渠道要在**任何**界面之前建好 —— 应用被闹钟广播拉起时根本没有 Activity；
 *  - "启动即修"要在进程起来时跑一次，而不是等用户点开某个页面。
 *
 * 注意一个已知副作用：应用被闹钟广播拉起时进程会先创建 Application，
 * 于是每次触发都会顺带跑一次 rescheduleAll()。它幂等、3 个槽位的开销可忽略。
 *
 * 包名 com.livetts.android 与 MainActivity/R 同包，所以不需要 import。
 */
class LivettsApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // ---- 1) 注入提醒模块依赖 App 结构的两项 ----
        ReminderConfig.smallIconRes = R.drawable.ic_stat_reminder
        ReminderConfig.mainActivityClass = MainActivity::class.java

        // ---- 2) 台词生成回调 ----
        // TODO(a1): 等人格层（LlmBridge / PersonaEngine）就绪后，在这里借用首页那**一个**
        //           实例：ReminderConfig.sayProvider = { kind -> personaHost?.trySay(kind) }
        //           千万不要 new 一个新引擎 —— 一个 llama context 约 1.3 GB。
        // 现在显式给 null = "不可用"（契约允许），界面会如实显示
        // "人格引擎未加载，已填入内置默认台词"，不会骗用户。
        ReminderConfig.sayProvider = { _ -> null }

        val appContext = applicationContext

        // ---- 3) 合规闸门：未同意当前隐私政策前，不建通知渠道、不初始化云端、不重排提醒 ----
        // 与鸿蒙 2.0.1 EntryAbility 一致：同意前不触碰提醒/云端；同意后由 MainActivity
        // startAfterConsent() 重新执行这些初始化（含依据已有 reminders.json 重排未来提醒）。
        if (!PrivacyConsent.isAgreed(filesDir)) {
            Log.i("LivettsBoot", "privacy not agreed yet: defer channel/cloud/reminder resync until consent")
            return
        }

        // ---- 4) 渠道 + 启动自愈 ----
        ReminderNotifier.ensureChannel(this)

        // ---- 5) 云端对话 / 联网智能：读配置 + 解密 Key + 判定地区（不联网；默认关闭，门控全关） ----
        try {
            CloudLlm.init(appContext)
            Log.i("LivettsCloud", "cloud init ok")
        } catch (t: Throwable) {
            Log.w("LivettsCloud", "cloud init failed: ${t.javaClass.simpleName}")
        }

        Thread {
            try {
                ReminderConfig.log("启动重排：" + ReminderResync.resync(appContext))
            } catch (t: Throwable) {
                ReminderConfig.log("启动重排异常：${t.javaClass.simpleName} ${t.message}")
            }
        }.start()
    }
}
