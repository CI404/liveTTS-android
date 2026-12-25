package com.livetts.android.core

import androidx.core.content.edit
import android.content.Context
import android.os.BatteryManager
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDateTime

internal object Companion {
    private fun prefs(ctx: Context, id: String?) = ctx.getSharedPreferences(
        "companion_" + (id ?: ".builtin"), Context.MODE_PRIVATE)
    fun memory(ctx: Context, id: String?) = prefs(ctx,id).getString("memory", "").orEmpty()
    fun save(ctx: Context, id: String?, notes: String) {
        prefs(ctx,id).edit { putString("memory", normalize(notes)) }
    }
    fun clear(ctx: Context, id: String) { prefs(ctx,id).edit { clear() } }
    fun normalize(notes: String) = notes.lines().map { it.trim().take(60) }.filter { it.isNotEmpty() }
        .distinct().takeLast(40).joinToString("\n")
    fun prompt(ctx: Context, id: String?, text: String): String {
        val memory = memory(ctx,id).takeLast(150)
        return if (memory.isBlank() || CloudChat.enabled) text else "关于用户的记忆：$memory\n$text"
    }

    fun greetings(ctx: Context,id: String?) = prefs(ctx,id).getBoolean("greet",false)
    fun enable(ctx: Context,id: String?, enabled: Boolean) {
        prefs(ctx,id).edit { putBoolean("greet",enabled) }
    }
    fun period(hour: Int) = when(hour) {
        in 7..11 -> "早安，今天有什么计划？" to "おはよう。今日は何をするの？"
        in 12..17 -> "下午好，要休息一下吗？" to "こんにちは。少し休まない？"
        in 18..21 -> "晚上好，今天过得怎么样？" to "こんばんは。今日はどうだった？"
        else -> null
    }
    fun greeting(ctx: Context,id: String?): Pair<String,String>? {
        if (!greetings(ctx,id)) return null
        val now = LocalDateTime.now()
        val line = period(now.hour) ?: return null
        val key = now.toLocalDate().toString() + line.first
        val p = prefs(ctx,id)
        if (p.getString("last","") == key) return null
        p.edit { putString("last",key) }
        return line
    }

    private val math = Regex("""(?:计算|算一下|算算)?\s*(-?\d{1,15}(?:\.\d{1,8})?)\s*([+*/×÷-])\s*(-?\d{1,15}(?:\.\d{1,8})?)\s*[=？?]?""")
    fun calculate(text: String): String? {
        val match = math.matchEntire(text.trim()) ?: return null
        val (left,op,right) = match.destructured
        val x = BigDecimal(left)
        val y = BigDecimal(right)
        return when (op) {
            "+" -> x+y
            "-" -> x-y
            "*","×" -> x*y
            else -> if (y.signum()==0) return "不能除以零" else x.divide(y, MathContext.DECIMAL64)
        }.stripTrailingZeros().toPlainString()
    }
    fun local(ctx: Context,id: String?,input: String): String? {
        calculate(input)?.let { return "计算结果为 $it" }
        if (input.startsWith("记住：") || input.startsWith("記住：")) {
            val note = input.substring(3).trim()
            if (note.isBlank()) return "请在冒号后写下要记住的内容"
            save(ctx,id,memory(ctx,id)+"\n"+note.take(60))
            return "已保存在当前角色的本地记忆中"
        }
        if (input in listOf("查看记忆","查看記憶")) return memory(ctx,id).ifBlank { "当前角色还没有记忆" }
        if (input in listOf("现在几点","現在幾點","现在几点了","現在幾點了"))
            return java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        if (input in listOf("手机电量","手機電量","电量","電量","还剩多少电")) return battery(ctx)
        return null
    }
    fun battery(ctx: Context): String {
        val value = ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (value != null && value in 0..100) "当前电量 $value%" else "无法读取当前电量"
    }
}
