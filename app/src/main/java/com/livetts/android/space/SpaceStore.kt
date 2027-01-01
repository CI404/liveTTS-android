package com.livetts.android.space

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * 计划与笔记的本地存储（`space_v1`）。
 *
 * 数据保护约定（P1 跨时区 / 历史数据兼容）：
 *  - 读取路径 [items] 绝不抛异常、绝不改写/清空 `items` 原始字符串；解码失败时先把损坏原文隔离到
 *    `items_quarantine`（含隔离时间与错误摘要），再返回安全结果：最近一次可用的 `rollback` 备份
 *    （若可解码）否则空列表。返回备份或空列表只是**临时视图**，不代表原数据被丢弃 —— 原 `items`
 *    与隔离副本都还在，[damageNotice] 会明确提示。
 *  - [save] 先完成 [Book.encode]（历史时间戳可编码；真正非法条目抛 IllegalArgumentException 且
 *    **不写任何键**），写盘前若发现当前 `items` 无法解码，会先隔离原文再写入新值（绝不静默覆盖）。
 *  - [recover] 用隔离原文（可解码时）或最近一次可用的回退备份恢复；恢复成功且损坏原文已归档/还原
 *    才清除隔离；[discardQuarantine] 是用户明确的“清除损坏数据”动作。
 *  - 所有时间戳均为 epoch 毫秒，读取/保存不依赖本地时区；显示日期由 `due.day()` 在 UI 层夹取。
 */
internal class SpaceStore(ctx:Context) {
    private val app=ctx.applicationContext
    private val p=app.getSharedPreferences("space_v1",Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ 读取

    /**
     * 读取计划与笔记。**不抛异常**：解码失败时隔离损坏原文并返回安全结果（见类注释）。
     * 不在此处写 `items`，也不把任何东西写回 `items`。
     */
    @Synchronized fun items():List<Item> {
        val raw=p.getString("items",null) ?: return emptyList()
        decodeOrNull(raw)?.let { return it }
        quarantine(raw)
        return fallbackRows()
    }

    /** 最近一次可用的回退备份（`rollback`，仅在可解码时）。 */
    private fun fallbackRows():List<Item> {
        val rb=p.getString("rollback",null) ?: return emptyList()
        return decodeOrNull(rb) ?: emptyList()
    }

    // ------------------------------------------------------------------ 保存

    /**
     * 保存计划与笔记。
     *
     * [Book.encode] 失败（例如新 rows 里有非法条目）时抛 IllegalArgumentException 且**不改任何键**
     * （调用方现有路径统一用 try/catch IllegalArgumentException 提示，原数据零覆盖）。
     * 历史时间戳（0、MAX_DAY_MS 等）只要在 [readableTimestamp] 范围内即可保存，跨时区不再失败。
     * `backup=true` 时把**当前可解码的**数据写入 `rollback`；当前数据损坏时不覆盖已有 `rollback`。
     */
    @Synchronized fun save(rows:List<Item>,backup:Boolean=false,undo:Boolean=false) {
        val raw=Book.encode(rows)
        val currentRaw=p.getString("items",null)
        val currentRows=currentRaw?.let { decodeOrNull(it) }
        val corruptRaw=if(currentRaw!=null && currentRows==null) currentRaw else null
        val existingQuarantine=p.getString("items_quarantine",null)
        val rotate=corruptRaw!=null && existingQuarantine!=null && existingQuarantine!=corruptRaw
        val now=System.currentTimeMillis()
        p.edit {
            if(backup && currentRows!=null) putString("rollback",Book.encode(currentRows))
            if(undo) remove("rollback")
            if(corruptRaw!=null) {
                // 覆盖前先隔离当前损坏原文：绝不静默覆盖原始数据
                if(rotate) {
                    putString("items_quarantine_prev",existingQuarantine)
                    putLong("items_quarantine_prev_at",p.getLong("items_quarantine_at",now))
                }
                putString("items_quarantine",corruptRaw)
                putLong("items_quarantine_at",now)
                putString("items_quarantine_error",errorOf(corruptRaw).take(200))
            }
            putString("items",raw)
        }
    }

    /** 回退备份原文（供“回退一次”预览；解码失败由调用方提示“备份无法读取”）。 */
    fun rollback()=p.getString("rollback",null)

    // ------------------------------------------------------------------ 损坏隔离 / 恢复 / 提示

    /** 当前 `items` 是否损坏（有内容但无法解码）。只读判断，不写盘。 */
    val itemsCorrupt:Boolean get() {
        val raw=p.getString("items",null) ?: return false
        return decodeOrNull(raw)==null
    }

    /** 隔离区里的损坏原文（原始字符串，绝不改写；复制/导出用）。 */
    val quarantinedRaw:String? get()=p.getString("items_quarantine",null)
    /** 隔离时间（epoch 毫秒，0=没有）。 */
    val quarantinedAt:Long get()=p.getLong("items_quarantine_at",0L)
    /** 隔离原因摘要（异常类型/消息，供诊断；不含原始内容）。 */
    val quarantineError:String? get()=p.getString("items_quarantine_error",null)

    /**
     * 给 UI 的明确提示；null = 数据健康且没有待处理的隔离数据。
     * 不依赖读取时是否已经调用过 [items]：`items` 损坏但尚未隔离时也会提示原文仍保留。
     */
    val damageNotice:String? get() {
        val raw=p.getString("items",null)
        val corrupt=raw!=null && decodeOrNull(raw)==null
        val q=p.getString("items_quarantine",null)
        val rb=p.getString("rollback",null)?.takeIf { decodeOrNull(it)!=null }
        return when {
            corrupt -> buildString {
                append("计划与笔记数据读取失败，原始内容已保留且未被覆盖")
                if(q!=null) append("，并已隔离保存")
                append(if(rb!=null) "；当前显示最近一次可用的回退备份（仅临时显示）。" else "；暂时没有可用的回退备份，列表显示为空，但原始数据未清空。")
                append("可尝试恢复、复制损坏数据或清除。")
            }
            q!=null -> "检测到已隔离的损坏数据；当前计划与笔记可正常使用。请先复制保存隔离原文，再清除隔离数据。"
            else -> null
        }
    }

    /** 是否还有需要用户处理的损坏/隔离数据。 */
    val needsAttention:Boolean get()=damageNotice!=null

    /** 损坏的 `items` 能否自动恢复（隔离原文或最近回退备份至少一个可解码）。 */
    val canRecover:Boolean get() {
        val raw=p.getString("items",null)
        if(raw!=null && decodeOrNull(raw)!=null) return false
        val q=p.getString("items_quarantine",null)
        if(q!=null && decodeOrNull(q)!=null) return true
        val rb=p.getString("rollback",null)
        return rb!=null && decodeOrNull(rb)!=null
    }

    /**
     * 尝试自动恢复 `items`：1) 隔离原文可解码 → 写回 `items` 并清隔离；
     * 2) 否则用最近一次可用的 `rollback` 备份恢复，先把损坏原文归档到 filesDir
     *    `space-quarantine/` 再清隔离（归档失败则保留隔离，不丢原文）；
     * 3) 当前 `items` 已可解码（无需恢复）或没有任何可用来源 → 返回 false，不改任何键。
     * 成功返回 true。
     */
    @Synchronized fun recover():Boolean {
        val raw=p.getString("items",null)
        if(raw!=null && decodeOrNull(raw)!=null) return false
        val q=p.getString("items_quarantine",null)
        val qRows=q?.let { decodeOrNull(it) }
        if(q!=null && qRows!=null) {
            p.edit {
                putString("items",Book.encode(qRows))
                clearQuarantine()
            }
            return true
        }
        val rb=p.getString("rollback",null)
        val rbRows=rb?.let { decodeOrNull(it) }
        if(rb!=null && rbRows!=null) {
            val original=q ?: raw
            val archived=original==null || archiveQuarantine(original)
            p.edit {
                putString("items",Book.encode(rbRows))
                if(archived) clearQuarantine()
            }
            return true
        }
        return false
    }

    /**
     * 用户明确的“清除损坏数据”：删除隔离副本（含上一份）；若当前 `items` 仍损坏，
     * 用可用的回退备份替换（没有备份时移除损坏的 `items`，列表为空）。返回是否改动了任何数据。
     * 清除前应通过 UI 二次确认并提示先复制/导出隔离原文；本方法不自动归档。
     */
    @Synchronized fun discardQuarantine():Boolean {
        var changed=false
        val curRaw=p.getString("items",null)
        val curCorrupt=curRaw!=null && decodeOrNull(curRaw)==null
        val rb=p.getString("rollback",null)?.takeIf { decodeOrNull(it)!=null }
        p.edit {
            if(p.contains("items_quarantine")) {
                remove("items_quarantine"); remove("items_quarantine_at"); remove("items_quarantine_error")
                changed=true
            }
            if(p.contains("items_quarantine_prev")) {
                remove("items_quarantine_prev"); remove("items_quarantine_prev_at")
                changed=true
            }
            if(curCorrupt) {
                if(rb!=null) putString("items",rb) else remove("items")
                changed=true
            }
        }
        return changed
    }

    /** 已归档（从回退备份恢复时保全）的损坏原文文件，最新在前。 */
    fun archivedQuarantine():List<File> = File(app.filesDir,"space-quarantine")
        .listFiles()?.filter { it.isFile && it.extension=="json" }
        ?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun archiveQuarantine(raw:String):Boolean = runCatching {
        val dir=File(app.filesDir,"space-quarantine").apply { mkdirs() }
        val f=File(dir,"items-${System.currentTimeMillis()}.json")
        f.writeText(raw,Charsets.UTF_8)
        f.isFile && f.length()>0
    }.getOrDefault(false)

    /** 把损坏原文隔离到 `items_quarantine`（同一原文不重复写；不同原文把旧隔离挪到 prev，不静默丢弃）。 */
    private fun quarantine(raw:String) {
        val error=errorOf(raw).take(200)
        val existing=p.getString("items_quarantine",null)
        if(existing==raw) {
            if(!p.contains("items_quarantine_at")) p.edit { putLong("items_quarantine_at",System.currentTimeMillis()) }
            return
        }
        val now=System.currentTimeMillis()
        p.edit {
            if(existing!=null) {
                putString("items_quarantine_prev",existing)
                putLong("items_quarantine_prev_at",p.getLong("items_quarantine_at",now))
            }
            putString("items_quarantine",raw)
            putLong("items_quarantine_at",now)
            putString("items_quarantine_error",error)
        }
    }

    private fun decodeOrNull(raw:String):List<Item>? = try { Book.decode(raw) } catch(_:Throwable) { null }
    private fun errorOf(raw:String):String = try { Book.decode(raw); "" }
        catch(e:Throwable) { (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName) }

    private fun SharedPreferences.Editor.clearQuarantine() {
        remove("items_quarantine"); remove("items_quarantine_at"); remove("items_quarantine_error")
        remove("items_quarantine_prev"); remove("items_quarantine_prev_at")
    }

    // ------------------------------------------------------------------ 专注 / 场景 / 相册（不变）

    fun focus(now:Long=System.currentTimeMillis()):Focus {
        val old=Focus(p.getLong("end",0),p.getLong("left",0),p.getInt("sessions",0))
        return old.tick(now).also { if(it!=old) setFocus(it) }
    }
    fun setFocus(f:Focus)=p.edit {
        putLong("end",f.end); putLong("left",f.remaining); putInt("sessions",f.sessions)
    }
    var scene:Int
        get()=p.getInt("scene",0)
        set(v)=p.edit { putInt("scene",v) }
    var digest:Boolean
        get()=p.getBoolean("digest",false)
        set(v)=p.edit { putBoolean("digest",v) }
    private val album=File(app.filesDir,"moments")
    fun photos()=album.listFiles()?.filter { it.extension=="img" }?.sortedByDescending { it.lastModified() }.orEmpty()
    fun addPhoto(uri:Uri) {
        require(uri.scheme=="content" && photos().size<30)
        album.mkdirs()
        val f=File.createTempFile("photo",".tmp",album)
        try {
            app.contentResolver.openInputStream(uri)!!.use { stream ->
                f.outputStream().use { out -> stream.copyLimited(out,12*1024*1024) }
            }
            val meta=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeFile(f.path,meta)
            require(meta.outWidth>0 && meta.outHeight>0)
            check(f.renameTo(File(album,UUID.randomUUID().toString()+".img")))
        } finally { f.delete() }
    }
}
internal fun InputStream.copyLimited(out:java.io.OutputStream,max:Int) {
    val buf=ByteArray(16384)
    var total=0
    while(true) {
        val n=read(buf)
        if(n<0) break
        require(n>0 && n<=max-total)
        total+=n
        out.write(buf,0,n)
    }
}
