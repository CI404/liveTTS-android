package com.livetts.android.space

import android.content.Context
import androidx.core.content.edit
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.util.UUID

internal class SpaceStore(ctx:Context) {
    private val app=ctx.applicationContext
    private val p=app.getSharedPreferences("space_v1",Context.MODE_PRIVATE)
    fun items()=p.getString("items",null)?.let(Book::decode).orEmpty()
    fun save(rows:List<Item>,backup:Boolean=false,undo:Boolean=false) {
        val raw=Book.encode(rows)
        p.edit {
            if(backup) putString("rollback",Book.encode(items()))
            if(undo) remove("rollback")
            putString("items",raw)
        }
    }
    fun rollback()=p.getString("rollback",null)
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
