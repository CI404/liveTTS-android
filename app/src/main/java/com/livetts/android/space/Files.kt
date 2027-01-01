package com.livetts.android.space

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.livetts.android.core.Companion as Memory
import kotlinx.coroutines.*
import java.io.*

@Composable private fun Photo(f:File,size:Int,modifier:Modifier) {
    val bitmap by produceState<android.graphics.Bitmap?>(null,f,size) {
        value=withContext(Dispatchers.IO) {
            val options=BitmapFactory.Options().apply {inJustDecodeBounds=true}
            BitmapFactory.decodeFile(f.path,options)
            options.inJustDecodeBounds=false
            while(maxOf(options.outWidth,options.outHeight)/options.inSampleSize>size) options.inSampleSize*=2
            BitmapFactory.decodeFile(f.path,options)
        }
    }
    bitmap?.let {Image(it.asImageBitmap(),"本地照片",modifier)}
}
@Composable internal fun Album(store:SpaceStore,image:Uri?,choose:(Uri?)->Unit) {
    val ctx=LocalContext.current
    val launch=rememberLauncherForActivityResult(GetContent(),choose)
    var photos by remember {mutableStateOf(emptyList<File>())}
    var open by remember {mutableStateOf<File?>(null)}
    var deleting by remember {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    LaunchedEffect(store) {photos=withContext(Dispatchers.IO) {store.photos()} }
    Panel {
        Label("共同相册   ·   ${photos.size}/30",true)
        Label("每张最多 12 MiB，仅在本机保存副本。点按查看大图。")
        if(!busy && photos.size<30) Pill("选择照片",true) {launch.launch("image/*")}
        if(busy) LinearProgressIndicator()
        Line { photos.forEach { f ->
            key(f) {Photo(f,360,Modifier.size(92.dp).clickable {open=f})}
        } }
    }
    if(image!=null) Confirm("保存到共同相册？","所有角色共用，原图不会被修改。",{choose(null)}) {
        choose(null);busy=true
        scope.launch {
            val ok=withContext(Dispatchers.IO) {runCatching {store.addPhoto(image)}.isSuccess}
            photos=withContext(Dispatchers.IO) {store.photos()}
            busy=false
            if(!ok) ctx.tip("无法添加，请检查格式、容量和图片大小")
        }
    }
    open?.let {f->
        if(deleting) Confirm("删除本地副本？","原图会保留。",{deleting=false}) {
            if(f.delete()) photos=photos-f else ctx.tip("删除失败")
            deleting=false;open=null
        } else Dialog(onDismissRequest={open=null}) {
            Panel {
                Photo(f,1920,Modifier.fillMaxWidth().heightIn(max=420.dp))
                Line {Pill("关闭"){open=null}; Pill("删除副本"){deleting=true}}
            }
        }
    }
}

@Composable internal fun Transfer(store:SpaceStore,id:String?,name:String,rows:List<Item>,refresh:()->Unit) {
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    val card=Memory.cardKey(id)
    var facts by rememberSaveable { mutableStateOf(false) }
    var undo by remember {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var preview by remember {mutableStateOf<String?>(null)}
    var commit by remember {mutableStateOf<()->Unit>({})}
    var canUndo by remember {mutableStateOf(Memory.rollback(ctx,id)!=null)}
    fun previewData(raw:String) {
        if(facts) {
            val next=Facts.decode(card,raw,!undo)
            preview="将替换 $name 的 ${next.size} 条记忆，不影响其他角色。"
            commit={Memory.update(ctx,id,next,!undo,undo);canUndo=!undo}
        } else {
            val next=Book.decode(raw)
            preview="将用文件中的 ${next.size} 条记录替换计划和笔记，保留计时与照片。"
            commit={
                // 导入与「回退一次」都是整本替换：即使任务 id/标题/到期完全相同，
                // 也不继承任何旧跟进授权（撤销全部，再落盘新书）。
                com.livetts.android.core.FollowUpCoordinator.onBookReplaced(ctx)
                store.save(next,!undo,undo);refresh()}
        }
    }
    val load=rememberLauncherForActivityResult(OpenDocument()) {uri->
        if(uri!=null) {
            busy=true
            scope.launch {
                try {
                    val raw=withContext(Dispatchers.IO) {
                        val out=ByteArrayOutputStream()
                        ctx.contentResolver.openInputStream(uri)!!.use {it.copyLimited(out,if(facts)400000 else 6000000)}
                        out.toByteArray().decodeToString(throwOnInvalidSequence=true)
                    }
                    previewData(raw)
                } catch(_:Exception) {ctx.tip("未导入，请确认文件类型、角色 ID 和内容格式")}
                finally {busy=false}
            }
        }
    }
    val save=rememberLauncherForActivityResult(CreateDocument("application/json")) {uri->
        if(uri!=null) {
            busy=true
            scope.launch {
                val ok=withContext(Dispatchers.IO) {
                    runCatching {
                        val raw=if(facts) Facts.encode(card,Memory.facts(ctx,id)).also {Facts.decode(card,it)} else Book.encode(rows)
                        ctx.contentResolver.openOutputStream(uri,"wt")!!.use {it.write(raw.toByteArray())}
                    }.isSuccess
                }
                busy=false;ctx.tip(if(ok)"已导出" else "导出失败，请检查内容和文件权限")
            }
        }
    }
    Panel {
        Label("本地数据迁移",true)
        Label("文件为明文 JSON，请妥善保存。角色记忆只可导入相同 ID。照片、日记、对话和密钥不会导出。")
        if(busy) LinearProgressIndicator()
    }
    for(memory in listOf(false,true)) Panel {
        Label(if(memory) "$name 的记忆" else "计划与笔记",true)
        if(!busy) Line {
            Pill("导出",true) {facts=memory;save.launch(if(memory)"facts.json" else "companion.json")}
            Pill("导入") {facts=memory;undo=false;load.launch(arrayOf("*/*"))}
            if(if(memory) canUndo else store.rollback()!=null) Pill("回退一次") {
                facts=memory;undo=true
                runCatching {previewData(if(memory) Memory.rollback(ctx,id)!! else store.rollback()!!)}
                    .onFailure {ctx.tip("备份无法读取")}
            }
        }
    }
    preview?.let { msg->Confirm(if(undo)"回退上次导入？" else "确认导入？",msg+if(undo)" 回退会覆盖导入后的修改。" else " 可回退一次。",
        {preview=null}) {commit();preview=null;ctx.tip("已保存")}}
}
