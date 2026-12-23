package com.livetts.android.core.proactive

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** `proactive.json` 读取结果：config/state 一定可用（坏文件/坏字段逐项回落默认），error 说明读失败原因。 */
data class ProactiveData(
    val config: ProactiveConfig,
    val state: ProactiveState,
    val error: String? = null,
)

/**
 * `filesDir/proactive.json` 的读写（对齐鸿蒙 `Proactive.ets` 的 PP 纯函数区 + 服务层容错口径）。
 *
 * 结构（字段名与鸿蒙一致，方便互相读）：
 * ```
 * { "version": 1,
 *   "config": { greetingEnabled, quietStart, quietEnd, eventEnabled, eventIntervalMin, eventChance,
 *               eventFrequency, eventMaxPerDay, weatherEnabled, llmEnabled, weatherTimeoutMs, llmTimeoutMs },
 *   "state":  { greeted: { "YYYY-MM-DD|slot": ts }, lastEventAt, eventDay, eventCount, recentEvents: [...] } }
 * ```
 *  - 文件不存在 → 默认值，不算错；
 *  - 坏 JSON / 非对象 / 读失败 → 默认值 + error 文案（不崩）；
 *  - 坏字段逐项回落默认（[mergeConfig] / [mergeState]）；
 *  - 写：`.tmp` + fsync + rename（原子），失败返回人话错误，不打断本次问候。
 */
object ProactiveStore {

    const val FILE_NAME: String = "proactive.json"

    fun fileOf(filesDir: File): File = File(filesDir, FILE_NAME)

    fun load(filesDir: File): ProactiveData {
        val f = fileOf(filesDir)
        if (!f.exists()) return ProactiveData(ProactiveRules.defaultConfig(), ProactiveRules.defaultState())
        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            return ProactiveData(
                ProactiveRules.defaultConfig(), ProactiveRules.defaultState(),
                "读 $FILE_NAME 失败：${t.message}（已改用默认值）",
            )
        }
        return parse(text)
    }

    /** 解析整份 JSON；坏 JSON 降级为默认值 + error。 */
    fun parse(text: String): ProactiveData {
        val root = try {
            JSONObject(text.removePrefix("\uFEFF").trim())
        } catch (t: Throwable) {
            return ProactiveData(
                ProactiveRules.defaultConfig(), ProactiveRules.defaultState(),
                "$FILE_NAME 不是合法 JSON（已改用默认值）",
            )
        }
        val cfgRaw = root.optJSONObject("config")
        val stRaw = root.optJSONObject("state")
        return ProactiveData(mergeConfig(cfgRaw), mergeState(stRaw))
    }

    private fun boolOrNull(o: JSONObject, key: String): Boolean? = o.opt(key) as? Boolean

    private fun numberOrNull(o: JSONObject, key: String): Double? {
        val v = o.opt(key) as? Number ?: return null
        val d = v.toDouble()
        return if (d.isFinite()) d else null
    }

    /** 坏字段逐项回落默认（与鸿蒙 `proactiveMergeConfig` 同口径）。 */
    fun mergeConfig(raw: JSONObject?): ProactiveConfig {
        val cfg = ProactiveRules.defaultConfig()
        if (raw == null) return cfg
        boolOrNull(raw, "greetingEnabled")?.let { cfg.greetingEnabled = it }
        (raw.opt("quietStart") as? String)?.let { s ->
            val n = ProactiveRules.normalizeHHMM(s)
            if (n.isNotEmpty()) cfg.quietStart = n
        }
        (raw.opt("quietEnd") as? String)?.let { e ->
            val n = ProactiveRules.normalizeHHMM(e)
            if (n.isNotEmpty()) cfg.quietEnd = n
        }
        if (cfg.quietStart == cfg.quietEnd) {
            cfg.quietStart = "23:30"
            cfg.quietEnd = "07:30"
        }
        boolOrNull(raw, "eventEnabled")?.let { cfg.eventEnabled = it }
        numberOrNull(raw, "eventIntervalMin")?.let { v ->
            if (v >= 5 && v <= 1440) cfg.eventIntervalMin = Math.round(v).toInt()
        }
        numberOrNull(raw, "eventChance")?.let { v ->
            if (v >= 0 && v <= 1) cfg.eventChance = v
        }
        (raw.opt("eventFrequency") as? String)?.let { v ->
            if (v == FREQ_LOW || v == FREQ_MEDIUM || v == FREQ_HIGH) cfg.eventFrequency = v
        }
        numberOrNull(raw, "eventMaxPerDay")?.let { v ->
            if (v >= 1 && v <= 20) cfg.eventMaxPerDay = Math.round(v).toInt()
        }
        boolOrNull(raw, "weatherEnabled")?.let { cfg.weatherEnabled = it }
        boolOrNull(raw, "llmEnabled")?.let { cfg.llmEnabled = it }
        numberOrNull(raw, "weatherTimeoutMs")?.let { v ->
            if (v >= 100 && v <= 10000) cfg.weatherTimeoutMs = Math.round(v).toInt()
        }
        numberOrNull(raw, "llmTimeoutMs")?.let { v ->
            if (v >= 200 && v <= 15000) cfg.llmTimeoutMs = Math.round(v).toInt()
        }
        return cfg
    }

    /** 清洗去重/事件状态（与鸿蒙 `proactiveMergeState` 同口径）。 */
    fun mergeState(raw: JSONObject?): ProactiveState {
        val st = ProactiveRules.defaultState()
        if (raw == null) return st
        (raw.opt("greeted") as? JSONObject)?.let { g ->
            var kept = 0
            val keys = g.keys()
            while (keys.hasNext() && kept < 128) {
                val k = keys.next()
                val v = g.opt(k) as? Number ?: continue
                val d = v.toDouble()
                if (k.length >= 10 && d.isFinite() && d > 0) {
                    st.greeted[k] = d.toLong()
                    kept++
                }
            }
        }
        numberOrNull(raw, "lastEventAt")?.let { if (it >= 0) st.lastEventAt = it.toLong() }
        (raw.opt("eventDay") as? String)?.let { st.eventDay = it }
        numberOrNull(raw, "eventCount")?.let { if (it >= 0) st.eventCount = Math.floor(it).toInt() }
        (raw.opt("recentEvents") as? JSONArray)?.let { arr ->
            val tmp = ArrayList<String>()
            for (i in 0 until minOf(arr.length(), 8)) {
                val s = arr.opt(i) as? String ?: continue
                tmp.add(s)
            }
            while (tmp.size > 5) tmp.removeAt(0)
            st.recentEvents = tmp
        }
        return st
    }

    fun encode(config: ProactiveConfig, state: ProactiveState): String {
        val cfg = JSONObject().apply {
            put("greetingEnabled", config.greetingEnabled)
            put("quietStart", config.quietStart)
            put("quietEnd", config.quietEnd)
            put("eventEnabled", config.eventEnabled)
            put("eventIntervalMin", config.eventIntervalMin)
            put("eventChance", config.eventChance)
            put("eventFrequency", config.eventFrequency)
            put("eventMaxPerDay", config.eventMaxPerDay)
            put("weatherEnabled", config.weatherEnabled)
            put("llmEnabled", config.llmEnabled)
            put("weatherTimeoutMs", config.weatherTimeoutMs)
            put("llmTimeoutMs", config.llmTimeoutMs)
        }
        val st = JSONObject().apply {
            put("greeted", JSONObject().apply { state.greeted.forEach { (k, v) -> put(k, v) } })
            put("lastEventAt", state.lastEventAt)
            put("eventDay", state.eventDay)
            put("eventCount", state.eventCount)
            put("recentEvents", JSONArray().apply { state.recentEvents.forEach { put(it) } })
        }
        return JSONObject().apply {
            put("version", 1)
            put("config", cfg)
            put("state", st)
        }.toString()
    }

    /** 原子写；返回 null = 成功，否则人话错误。 */
    fun save(filesDir: File, config: ProactiveConfig, state: ProactiveState): String? {
        val target = fileOf(filesDir)
        val tmp = File(target.parentFile, FILE_NAME + ".tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(encode(config, state).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (tmp.renameTo(target)) return null
            // 个别文件系统 rename 覆盖会失败：先删旧文件再 rename（最坏丢这一次修改）。
            if (target.exists() && target.delete() && tmp.renameTo(target)) return null
            tmp.delete()
            "写 $FILE_NAME 失败：无法替换旧文件"
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            "写 $FILE_NAME 失败：${t.message}"
        }
    }
}
