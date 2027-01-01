package com.livetts.android.space

import android.app.DatePickerDialog
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.livetts.android.core.CardStore
import com.livetts.android.core.FollowUp
import com.livetts.android.core.FollowUpCoordinator

@Composable internal fun Plans(rows:List<Item>,today:LocalDate,draft:String,write:(String)->Unit,
    save:(List<Item>)->Unit,header:@Composable ()->Unit) {
    val ctx=LocalContext.current
    val keyboard=LocalSoftwareKeyboardController.current
    val focus=LocalFocusManager.current
    val scope=rememberCoroutineScope()
    var date by rememberSaveable { mutableStateOf(today) }
    var mode by rememberSaveable { mutableStateOf(Filter.DAY) }
    var query by rememberSaveable { mutableStateOf("") }
    var batch by remember { mutableStateOf(emptyList<Item>()) }
    var fromNote by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Item?>(null) }
    var editing by remember { mutableStateOf<Item?>(null) }
    var followUpTarget by remember { mutableStateOf<Item?>(null) }
    var authorizedIds by remember { mutableStateOf(emptySet<String>()) }
    val list=rememberLazyListState()
    val found=remember(rows,mode,date,query) { Book.view(rows,mode,date,query) }
    fun update(action:()->Unit) {
        try { action() } catch(e:IllegalArgumentException) { ctx.tip(e.message ?: "请检查输入") }
    }
    fun refreshAuths() {
        scope.launch {
            authorizedIds = withContext(Dispatchers.IO) {
                val cardId = CardStore.activeId(ctx)
                // 只显示**当前角色**的有效授权：同一 taskId 可能授权给过别的角色
                // （例如 B 有授权、当前是 A），不能把它显示成当前角色「已授权」。
                // 已消耗（dismissed/lastTriggeredAt>0）的一次性授权也不算「授权中」。
                FollowUpCoordinator.authorizations(ctx)
                    .filter { it.cardId == cardId && !it.dismissed && it.lastTriggeredAt <= 0L }
                    .map { it.taskId }
                    .toSet()
            }
        }
    }
    LaunchedEffect(Unit) { refreshAuths() }
    /** 所有修改路径（完成/恢复/延期/编辑/删除）统一让旧授权失效。 */
    fun commit(next:List<Item>) {
        scope.launch(Dispatchers.IO) { FollowUpCoordinator.syncWithRows(ctx,next) }
        save(next)
        refreshAuths()
    }
    fun reset() { scope.launch { list.scrollToItem(2) } }
    fun select(f:Filter) {mode=f;query="";reset()}
    fun launch(i:Intent) { runCatching { ctx.startActivity(i) }.onFailure { ctx.tip("没有可用的系统应用") } }
    LazyColumn(state=list,verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=50.dp)) {
        item { header() }
        item {
            Panel {
                Line {
                    Pill(date.toString()) {
                        DatePickerDialog(ctx,{_,y,m,d->date=LocalDate.of(y,m+1,d);mode=Filter.DAY},
                            date.year,date.monthValue-1,date.dayOfMonth).show()
                    }
                    Pill("今天",date==today) {date=today;mode=Filter.DAY}
                    Pill("明天",date==today.plusDays(1)) {date=today.plusDays(1);mode=Filter.DAY}
                }
                Input(draft,"写下计划或笔记，用顿号或换行拆分",7230,write)
                Line {
                    Pill("预览计划",true) { update {batch=Book.split(draft).map { Item(it,date.time()) }} }
                    Pill("存笔记") { update {
                        require(draft.trim().length in 1..1000) {"笔记限 1–1000 字"}
                        batch=listOf(Item(draft.trim(),date.time(),"note"))
                    } }
                }
            }
        }
        item {
            Line {
                listOf("按日","待办","完成","笔记").forEachIndexed { i,s ->
                    Pill(s,mode.ordinal==i) {select(Filter.entries[i])}
                }
            }
            Input(query,if(mode==Filter.NOTES) "搜索笔记" else "搜索任务",240) {query=it}
            Spacer(Modifier.height(8.dp))
            Label((if(mode==Filter.DAY) "$date  " else "")+mode.scope+"  ·  "+found.size)
        }
        items(found,key={it.id}) { x ->
            Panel {
                Label(x.title,true,if(x.done) muted else ink)
                Label((if(x.note) "笔记" else if(x.done) "已完成" else "待办")+"  ·  "+x.due.day())
                Line {
                    if(x.note) Pill("转为待办",true) {update {batch=Book.split(x.title).map {Item(it,date.time())};fromNote=true}}
                    else {
                        Pill(if(x.done) "恢复" else "完成",!x.done) {update {commit(Book.change(rows,x,x.copy(done=!x.done)))}}
                        if(!x.done) {
                            Pill("延期一天") {update {commit(Book.change(rows,x,x.copy(due=x.due.day().plusDays(1).time())))}}
                            val granted=x.id in authorizedIds
                            Pill(if(granted) "撤销跟进" else "请角色跟进",granted) {
                                if(granted) {
                                    scope.launch(Dispatchers.IO) { FollowUpCoordinator.revoke(ctx,x.id) }
                                    refreshAuths()
                                    ctx.tip("已撤销跟进")
                                } else {
                                    followUpTarget=x
                                }
                            }
                        }
                    }
                    Pill("编辑") {editing=x}
                    Pill("删除") {deleting=x}
                }
            }
        }
        if(found.isEmpty()) item { Label(if(query.isBlank()) "这里暂时没有记录" else "没有匹配的记录") }
        item {
            Line {
                Pill("日历") {launch(Intent(Intent.ACTION_VIEW,android.provider.CalendarContract.CONTENT_URI.buildUpon().appendPath("time").appendPath(date.time().toString()).build()))}
                Pill("时钟") {launch(Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS))}
                Pill("系统设置") {launch(Intent(android.provider.Settings.ACTION_SETTINGS))}
                Pill("返回顶部") {scope.launch {list.scrollToItem(0)}}
            }
        }
    }
    if(batch.isNotEmpty()) {
        val note=batch.first().note
        Confirm(if(note) "保存笔记" else "$date · ${batch.size} 项计划",batch.joinToString("\n") { "• "+it.title },
            {batch=emptyList();fromNote=false}) { update {
                val next=Book.add(rows,batch)
                save(next)
                if(!fromNote) write("")
                fromNote=false
                batch=emptyList()
                focus.clearFocus();keyboard?.hide()
                select(if(note) Filter.NOTES else Filter.DAY)
            } }
    }
    deleting?.let { x -> Confirm("删除这条记录？",x.title,{deleting=null}) {
        update {commit(Book.change(rows,x,null))};deleting=null
    } }
    editing?.let { x ->
        var text by remember(x) {mutableStateOf(x.title)}
        AlertDialog(onDismissRequest={editing=null},title={Label("编辑",true)},text={
            Input(text,"正文",if(x.note)1000 else 240) {text=it}
        },confirmButton={Pill("保存",true) {update {commit(Book.change(rows,x,x.copy(title=text.trim())));editing=null}}},
            dismissButton={Pill("取消"){editing=null}})
    }
    followUpTarget?.let { x ->
        val cardName=CardStore.active(ctx)?.name ?: "当前角色"
        Confirm("请「$cardName」跟进？",FollowUp.CONFIRM_TEXT,{followUpTarget=null}) {
            followUpTarget=null
            val cardId=CardStore.activeId(ctx)
            if(cardId==null) { ctx.tip("请先选择角色"); return@Confirm }
            if(FollowUp.isSensitive(x.title)) {
                ctx.tip("含敏感信息的待办不能开启跟进")
                return@Confirm
            }
            val task=FollowUp.Task(x.id,x.title,x.due,x.done,x.note)
            scope.launch(Dispatchers.IO) {
                val ok=FollowUpCoordinator.grant(ctx,task,cardId)
                withContext(Dispatchers.Main) {
                    refreshAuths()
                    ctx.tip(if(ok) "已允许角色跟进一次" else "无法开启跟进")
                }
            }
        }
    }
}
