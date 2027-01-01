package com.livetts.android.space

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import com.livetts.android.core.Companion as Memory
import com.livetts.android.core.CardStore
import com.livetts.android.core.Dialogue
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.LocalTime

/** 清空日记的确认步骤：当前角色一次确认，全部角色两次独立确认。 */
internal enum class DiaryClearStep { NONE, CURRENT, ALL_FIRST, ALL_SECOND }

internal object DiaryClearFlow {
    fun request(step: DiaryClearStep, all: Boolean): DiaryClearStep = when {
        all -> if (step == DiaryClearStep.ALL_FIRST) DiaryClearStep.ALL_SECOND else DiaryClearStep.ALL_FIRST
        else -> DiaryClearStep.CURRENT
    }
    /** 只有当前角色的一次确认或全部角色的第二次确认才允许执行清空。 */
    fun confirmed(step: DiaryClearStep): Boolean =
        step == DiaryClearStep.CURRENT || step == DiaryClearStep.ALL_SECOND
    fun title(step: DiaryClearStep): String = when (step) {
        DiaryClearStep.CURRENT -> "清空当前角色日记？"
        DiaryClearStep.ALL_FIRST -> "清空全部角色的日记？"
        DiaryClearStep.ALL_SECOND -> "再次确认：清空全部角色的日记？"
        DiaryClearStep.NONE -> ""
    }
    fun body(step: DiaryClearStep, name: String): String = when (step) {
        DiaryClearStep.CURRENT -> "只清空「$name」最近 30 天的日记；记忆、对话、角色状态、计划和提醒会保留。"
        DiaryClearStep.ALL_FIRST, DiaryClearStep.ALL_SECOND ->
            "危险操作：这将清空所有角色的日记，操作不可撤销；记忆、对话、角色状态、计划和提醒会保留。"
        DiaryClearStep.NONE -> ""
    }
}

/** 仅移除 journal 键，绝不调用 Memory.clear（保留事实/记忆/对话/计划/提醒等）。 */
internal fun executeDiaryClear(ctx: android.content.Context, id: String?, all: Boolean) {
    if (all) {
        Memory.clearDiary(ctx, null)
        CardStore.list(ctx).forEach { Memory.clearDiary(ctx, it.id) }
    } else Memory.clearDiary(ctx, id)
}

/** 清空最近对话的确认步骤（DS-14）：当前角色一次确认，全部角色两次独立确认（与清空日记同口径）。 */
internal enum class RecentClearStep { NONE, CURRENT, ALL_FIRST, ALL_SECOND }

internal object RecentClearFlow {
    fun request(step: RecentClearStep, all: Boolean): RecentClearStep = when {
        all -> if (step == RecentClearStep.ALL_FIRST) RecentClearStep.ALL_SECOND else RecentClearStep.ALL_FIRST
        else -> RecentClearStep.CURRENT
    }
    /** 只有当前角色的一次确认或全部角色的第二次确认才允许执行清空。 */
    fun confirmed(step: RecentClearStep): Boolean =
        step == RecentClearStep.CURRENT || step == RecentClearStep.ALL_SECOND
    fun title(step: RecentClearStep): String = when (step) {
        RecentClearStep.CURRENT -> "清空当前角色的最近对话？"
        RecentClearStep.ALL_FIRST -> "清空全部角色的最近对话？"
        RecentClearStep.ALL_SECOND -> "再次确认：清空全部角色的最近对话？"
        RecentClearStep.NONE -> ""
    }
    fun body(step: RecentClearStep, name: String): String = when (step) {
        RecentClearStep.CURRENT ->
            "将删除「$name」保存在本机的最近对话记录，之后角色不再引用这些内容接话。已记住的事实与记忆、每日日记、角色状态、计划和提醒都会保留；此操作无法撤销。"
        RecentClearStep.ALL_FIRST, RecentClearStep.ALL_SECOND ->
            "危险操作：这将删除所有角色保存在本机的最近对话记录，操作不可撤销；每个角色已记住的事实与记忆、每日日记、角色状态、计划和提醒都会保留。"
        RecentClearStep.NONE -> ""
    }
}

/**
 * 清空最近对话（只删 `companion_<card>` 的 `chat` 键 + 该角色的内存会话 turns/context）。
 * 绝不调用 Companion.clear / clearDiary：事实与记忆、日记、角色状态、计划（space_v1）、提醒（reminders）原样保留。
 * @param all true = 全部角色（含内置角色 .builtin 与卡目录下的所有角色）；false = 仅 id（null = 内置角色）
 */
internal fun executeRecentClear(ctx: android.content.Context, id: String?, all: Boolean) {
    if (all) {
        Dialogue.forgetAll()
        val cardIds = CardStore.list(ctx).map { it.id } +
            (runCatching { CardStore.cardsDir(ctx).listFiles() }.getOrNull() ?: emptyArray())
                .filter { it.isDirectory && !it.name.startsWith(".") }.map { it.name }
        (listOf<String?>(null) + cardIds).distinct().forEach { Memory.clearRecent(ctx, it) }
    } else {
        Dialogue.forget(id)
        Memory.clearRecent(ctx, id)
    }
}

/** 最近对话展示用时间格式：`2027/1/1  15:04`（非法/非正时间戳返回空串）。 */
internal object RecentChatFormat {
    fun timeLabel(at: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (at <= 0L) return ""
        return runCatching {
            val t = Instant.ofEpochMilli(at).atZone(zone)
            "${t.year}/${t.monthValue}/${t.dayOfMonth}  " +
                t.hour.toString().padStart(2, '0') + ":" + t.minute.toString().padStart(2, '0')
        }.getOrDefault("")
    }
}

@Composable internal fun Memories(id:String?,name:String) {
    val ctx=LocalContext.current
    var facts by remember(id) {mutableStateOf(Memory.facts(ctx,id))}
    var query by rememberSaveable {mutableStateOf("")}
    var editing by remember {mutableStateOf<Fact?>(null)}
    var deleting by remember {mutableStateOf<Fact?>(null)}
    var diary by remember(id) {mutableStateOf(Memory.diary(ctx,id))}
    var clear by remember {mutableStateOf(DiaryClearStep.NONE)}
    val scope=rememberCoroutineScope()
    LaunchedEffect(id) { Memory.lastFactsError?.let { ctx.tip(it) } }
    fun save(next:List<Fact>):Boolean {
        if(next.size>40 || next.distinctBy {it.text}.size!=next.size || next.distinctBy {it.key}.size!=next.size) {
            ctx.tip("最多 40 条，不能重复");return false
        }
        if(!Memory.updateIfCurrent(ctx,id,facts,next)) {
            facts=Memory.facts(ctx,id);ctx.tip("记忆已更新，请重试");return false
        }
        facts=next
        return true
    }
    Panel {
        Label("$name 的记忆   ·   ${facts.size}/40",true)
        Label("锁定的记忆优先用于本地对话，纠错或删除会重置对话上下文。")
        Input(query,"搜索记忆",60) {query=it}
        Pill("添加记忆",true) {editing=Fact("")}
    }
    facts.filter {it.text.contains(query.trim(),true)}.sortedByDescending {it.locked}.forEach { x ->
        Panel {
            Label(x.text,true)
            Label(when(x.source) {"import"->"文件导入";"manual"->"手动记录";else->"对话记录"}+if(x.locked)"  ·  已锁定" else "")
            Line {
                Pill(if(x.locked)"解锁" else "锁定",x.locked) {save(facts.map {if(it==x)x.copy(locked=!x.locked) else it})}
                Pill("纠错") {editing=x}
                Pill("删除") {deleting=x}
            }
        }
    }
    Panel {
        Label("最近 30 天的日记",true)
        if(diary.isEmpty()) Label("最近 30 天还没有日记。完成一次对话后，回到这里查看。")
        diary.forEach {Label(it)}
        Line {
            if(diary.isNotEmpty()) Pill("清空日记"){clear=DiaryClearFlow.request(clear,false)}
            Pill("清空全部角色的日记"){clear=DiaryClearFlow.request(clear,true)}
        }
    }
    RecentChatPanel(id, name)
    if(clear!=DiaryClearStep.NONE) Confirm(DiaryClearFlow.title(clear),DiaryClearFlow.body(clear,name),
        {clear=DiaryClearStep.NONE}) {
        if(!DiaryClearFlow.confirmed(clear)) {
            clear=DiaryClearFlow.request(clear,true)
        } else {
            val all=clear==DiaryClearStep.ALL_SECOND
            clear=DiaryClearStep.NONE
            scope.launch {
                withContext(Dispatchers.IO) {executeDiaryClear(ctx,id,all)}
                diary=Memory.diary(ctx,id)
            }
        }
    }
    deleting?.let {x->Confirm("删除这条记忆？",x.text,{deleting=null}) {save(facts-x);deleting=null}}
    editing?.let {x->
        var text by remember(x) {mutableStateOf(x.text)}
        AlertDialog(onDismissRequest={editing=null},title={Label("记录给 $name",true)},text={Input(text,"非敏感内容，限 60 字",60){text=it}},
            confirmButton={Pill("保存",true) {
                val s=text.trim()
                if(!Facts.valid(s) || !Facts.safeKey(x.kind,s)) ctx.tip("请输入单行、非敏感内容")
                else {
                    val changed=x.copy(text=s,key=x.kind+":"+s,source="manual",updated=System.currentTimeMillis())
                    if(save(if(x.text.isEmpty()) facts+changed else facts.map {if(it==x) changed else it})) editing=null
                }
            }},dismissButton={Pill("取消"){editing=null}})
    }
}

@Composable internal fun Scenes(name:String,scene:Int,focusing:Boolean,cards:()->Unit,change:(Int)->Unit) {
    val ctx=LocalContext.current
    val hour=LocalTime.now().hour
    val state=when { focusing->"陪你专注";hour<6->"安静休息";hour<12->"在窗边读书";hour<18->"在书桌旁画画";else->"正在整理今天的日记" }
    val others by produceState(emptyList<String>(),name) {
        value=withContext(Dispatchers.IO) {(listOf("HK416")+CardStore.list(ctx).map {it.name}).distinct()-name}
    }
    var peer by rememberSaveable {mutableStateOf("")}
    Panel(sceneColor(scene)) {
        Label("$name  ·  $state",true)
        Line {listOf("随时间","晴空","暮色","松林").forEachIndexed { i,t -> Pill(t,scene==i){change(i)} }}
        Pill("切换角色与绑定外观",action=cards)
    }
    Panel {
        Label("双人小剧场",true)
        Label(if(others.isEmpty()) "导入另一位角色后即可开始" else "选一位搭档，看看此刻的故事")
        Line {others.forEach {n-> Pill(n,n==peer){peer=n}}}
        if(peer in others) {
            val invite=when {focusing->"一起安静地工作一会儿？";hour<18->"去窗边读会儿书吧。";else->"一起翻翻今天的照片吧。"}
            val answer=when {focusing->"好，我来守着时间。";hour<18->"好，我带上书签。";else->"好，我先挑一张喜欢的。"}
            Label("$name   ·   $peer，你来了。",color=mint)
            Label("$peer   ·   $invite")
            Label("$name   ·   $answer",color=mint)
            Label("$peer   ·   那就说好了。")
        }
    }
}
