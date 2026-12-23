package com.livetts.android.core.controls

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 三个用户开关（默认值就是产品语义，改默认值前先读 docs/CAPABILITIES_AND_PERSONA.md）：
 *
 * | 字段 | 存储键 | 默认 | 含义 |
 * |---|---|---|---|
 * | [voiceMuted] | `voice_muted` | `false` | 静音：不朗读（默认正常朗读） |
 * | [touchInteraction] | `touch_interaction` | `true` | 触摸角色互动（默认开启） |
 * | [restoreLastScreen] | `restore_last_screen` | `false` | 启动时恢复上次页面（默认每次从角色页开始） |
 *
 * 「上次停留的页面名」也存在同一个文件里（`last_screen`），但它是运行状态而不是用户开关：
 * 始终随页面切换更新；是否使用它由 [restoreLastScreen] 决定（关闭时保留但忽略）。
 */
data class UserControls(
    val voiceMuted: Boolean = false,
    val touchInteraction: Boolean = true,
    val restoreLastScreen: Boolean = false,
)

/** `filesDir/user_controls.json` 的完整内容。 */
data class ControlsSnapshot(
    val controls: UserControls = UserControls(),
    val lastScreen: String? = null,
)

/**
 * 三开关 + 上次页面的唯一落盘实现：`filesDir/user_controls.json`（UTF-8 无 BOM）。
 *
 *  - 文件不存在 / 空 / 坏 JSON / 读异常 → **全部按默认值**并写日志（[logger]，接线方注入 Log.w）；
 *  - 某个字段缺失或类型不对 → 该字段用默认值并写日志（不静默沿用错误值）；
 *  - 写入：临时文件 + fsync + 原子替换；任何失败返回 `false`，调用方必须保持原状态并提示用户；
 *  - 读改写用 [update] 串行化，避免「切页面」和「拨开关」互相覆盖同一文件里的其他字段。
 *
 * 纯 Kotlin + java.io/java.nio + org.json（单测有真实 org.json），JVM 可直接测。
 */
object ControlsStore {

    const val FILE_NAME: String = "user_controls.json"
    const val VERSION: Int = 1
    const val KEY_VOICE_MUTED: String = "voice_muted"
    const val KEY_TOUCH_INTERACTION: String = "touch_interaction"
    const val KEY_RESTORE_LAST_SCREEN: String = "restore_last_screen"
    const val KEY_LAST_SCREEN: String = "last_screen"

    /** 读盘异常 / 非法值的日志出口。 */
    @Volatile
    var logger: ((String) -> Unit)? = null

    private val lock = Any()

    fun fileOf(filesDir: File): File = File(filesDir, FILE_NAME)

    /**
     * 读文件（永不抛异常）。缺省 → 默认值；坏文件 / 字段非法 → 默认值 + 日志。
     * 注意：有文件且值非法时，不尝试从旧值猜测，严格按默认值（默认方向：不静音、可互动、不恢复）。
     */
    fun read(filesDir: File): ControlsSnapshot {
        val f = fileOf(filesDir)
        if (!f.exists()) return ControlsSnapshot()
        return try {
            if (!f.isFile) {
                warn("[controls] read failed: $FILE_NAME is not a regular file -> defaults")
                return ControlsSnapshot()
            }
            val text = f.readText(Charsets.UTF_8).trim()
            if (text.isEmpty()) {
                warn("[controls] read failed: $FILE_NAME is empty -> defaults")
                return ControlsSnapshot()
            }
            val root = JSONObject(text)
            val defaults = UserControls()
            val voiceMuted = readBool(root, KEY_VOICE_MUTED, defaults.voiceMuted)
            val touch = readBool(root, KEY_TOUCH_INTERACTION, defaults.touchInteraction)
            val restore = readBool(root, KEY_RESTORE_LAST_SCREEN, defaults.restoreLastScreen)
            val last = readString(root, KEY_LAST_SCREEN)
            ControlsSnapshot(UserControls(voiceMuted, touch, restore), last)
        } catch (t: Throwable) {
            warn("[controls] read failed: ${t.javaClass.simpleName}: ${t.message} -> defaults")
            ControlsSnapshot()
        }
    }

    /**
     * 读改写：读当前文件 → 应用 [change] → 写回。返回是否写盘成功。
     * 读失败时按默认值继续（随后整份写回合法 JSON）。
     */
    fun update(filesDir: File, change: (ControlsSnapshot) -> ControlsSnapshot): Boolean = synchronized(lock) {
        val current = read(filesDir)
        val next = change(current)
        write(filesDir, next)
    }

    private fun readBool(root: JSONObject, key: String, default: Boolean): Boolean {
        if (!root.has(key)) return default
        val v = root.opt(key)
        if (v is Boolean) return v
        warn("[controls] invalid value for $key (${v?.javaClass?.simpleName ?: "null"}) -> default $default")
        return default
    }

    private fun readString(root: JSONObject, key: String): String? {
        if (!root.has(key) || root.isNull(key)) return null
        val v = root.opt(key)
        if (v is String) return v.trim().takeIf { it.isNotEmpty() }
        warn("[controls] invalid value for $key (${v?.javaClass?.simpleName ?: "null"}) -> null")
        return null
    }

    private fun write(filesDir: File, snapshot: ControlsSnapshot): Boolean {
        if (!filesDir.isDirectory) {
            warn("[controls] write failed: filesDir is not a directory")
            return false
        }
        val target = fileOf(filesDir)
        val bytes = (encode(snapshot) + "\n").toByteArray(Charsets.UTF_8)
        val tmp = File(filesDir, "$FILE_NAME.tmp")
        return try {
            FileOutputStream(tmp, false).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val from = tmp.toPath()
            val to = target.toPath()
            try {
                Files.move(
                    from,
                    to,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            warn("[controls] write failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /** 供测试/排查：把快照编码成 JSON 文本（不带结尾换行）。 */
    fun encode(snapshot: ControlsSnapshot): String {
        val root = JSONObject()
        root.put("version", VERSION)
        root.put(KEY_VOICE_MUTED, snapshot.controls.voiceMuted)
        root.put(KEY_TOUCH_INTERACTION, snapshot.controls.touchInteraction)
        root.put(KEY_RESTORE_LAST_SCREEN, snapshot.controls.restoreLastScreen)
        snapshot.lastScreen?.let { root.put(KEY_LAST_SCREEN, it) }
        return root.toString()
    }

    private fun warn(msg: String) {
        runCatching { logger?.invoke(msg) }
    }
}

/**
 * 进程内的开关缓存：给热路径（朗读入口 / 触摸回调）零 IO 读取，同时负责「写盘成功才更新内存」。
 *
 * 启动时 [load] 读一次盘；之后所有修改都走 [setVoiceMuted] / [setTouchInteraction] /
 * [setRestoreLastScreen]。写盘失败返回 false 且**不**更新内存值，UI 据此保持原开关并红字报错。
 */
object UserControlsState {

    @Volatile
    var voiceMuted: Boolean = false
        private set

    @Volatile
    var touchInteraction: Boolean = true
        private set

    @Volatile
    var restoreLastScreen: Boolean = false
        private set

    /** 读盘并刷新进程缓存（缺省/坏文件按默认值，日志由 [ControlsStore.logger] 记录）。 */
    fun load(filesDir: File): UserControls {
        val c = ControlsStore.read(filesDir).controls
        voiceMuted = c.voiceMuted
        touchInteraction = c.touchInteraction
        restoreLastScreen = c.restoreLastScreen
        return c
    }

    fun setVoiceMuted(filesDir: File, muted: Boolean): Boolean {
        val ok = ControlsStore.update(filesDir) {
            it.copy(controls = it.controls.copy(voiceMuted = muted))
        }
        if (ok) voiceMuted = muted
        return ok
    }

    fun setTouchInteraction(filesDir: File, enabled: Boolean): Boolean {
        val ok = ControlsStore.update(filesDir) {
            it.copy(controls = it.controls.copy(touchInteraction = enabled))
        }
        if (ok) touchInteraction = enabled
        return ok
    }

    fun setRestoreLastScreen(filesDir: File, enabled: Boolean): Boolean {
        val ok = ControlsStore.update(filesDir) {
            it.copy(controls = it.controls.copy(restoreLastScreen = enabled))
        }
        if (ok) restoreLastScreen = enabled
        return ok
    }

    /**
     * 记住上次停留的页面（只在 MAIN 的页面切换时调用）。
     * 无论恢复开关是否开启都更新：关闭恢复时保留但忽略；之后重新打开即按最近一次停留页面恢复。
     */
    fun recordLastScreen(filesDir: File, screenName: String): Boolean =
        ControlsStore.update(filesDir) { it.copy(lastScreen = screenName) }

    /** 冷启恢复用：恢复开关关闭 → null（总是角色页）；开启 → 盘上记录（非法名由 RestorePolicy 处理）。 */
    fun lastScreenForRestore(filesDir: File): String? {
        if (!restoreLastScreen) return null
        return ControlsStore.read(filesDir).lastScreen
    }
}
