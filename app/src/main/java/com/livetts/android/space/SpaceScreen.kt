package com.livetts.android.space

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.reminder.ReminderStore
import com.livetts.android.ui.LivettsPalette as P
import com.livetts.android.ui.livettsMaterialColors
import kotlinx.coroutines.*
import java.time.*

internal val ink=P.text
internal val muted=P.textSecondary
internal val mint=P.primary
internal fun Context.tip(s:String)=Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
internal val tabs=listOf("计划","专注","记忆","相册","角色","迁移")
internal fun sceneColor(n:Int)=when(n) {
    1 -> P.sceneDay
    2 -> P.sceneDusk
    3 -> P.sceneNight
    else -> if(LocalTime.now().hour in 6..17) P.sceneDay else P.sceneDusk
}
@Composable internal fun Label(s:String,strong:Boolean=false,color:Color=if(strong) ink else muted) {
    Text(s,color=color,fontSize=if(strong) 17.sp else 14.sp,lineHeight=if(strong) 25.sp else 21.sp,
        fontWeight=if(strong) FontWeight.SemiBold else FontWeight.Normal)
}
@Composable internal fun Pill(s:String,selected:Boolean=false,action:()->Unit) {
    Surface(onClick=action,shape=RoundedCornerShape(16.dp),color=if(selected) mint else P.cardHighest,
        modifier=Modifier.heightIn(min=48.dp)) {
        Box(Modifier.padding(horizontal=15.dp,vertical=10.dp),contentAlignment=Alignment.Center) {
            Text(s,color=if(selected) P.onPrimary else ink,fontWeight=FontWeight.Medium,fontSize=15.sp)
        }
    }
}
/** 顶部页签：比 Pill 紧凑，6 个页签在 393dp 以上一行排完，窄屏/大字号自动换行不裁切。 */
@Composable private fun TabPill(s:String,selected:Boolean,action:()->Unit) {
    Surface(onClick=action,shape=RoundedCornerShape(16.dp),color=if(selected) mint else P.cardHighest,
        modifier=Modifier.heightIn(min=48.dp)) {
        Box(Modifier.padding(horizontal=11.dp,vertical=10.dp),contentAlignment=Alignment.Center) {
            Text(s,color=if(selected) P.onPrimary else ink,fontWeight=FontWeight.Medium,fontSize=14.sp,maxLines=1)
        }
    }
}
@Composable internal fun Panel(bg:Color=P.card,body:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().background(bg,RoundedCornerShape(22.dp)).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp),content=body)
}
@Composable internal fun Line(body:@Composable FlowRowScope.()->Unit) {
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp),content=body)
}
@Composable internal fun Input(s:String,hint:String,limit:Int=1000,change:(String)->Unit) {
    OutlinedTextField(s,{change(it.take(limit))},Modifier.fillMaxWidth(),label={ Text(hint) },
        shape=RoundedCornerShape(16.dp),maxLines=5)
}
@Composable internal fun Confirm(title:String,info:String,no:()->Unit,yes:()->Unit) {
    AlertDialog(onDismissRequest=no,title={Label(title,true)},text={
        Column(Modifier.verticalScroll(rememberScrollState())) { Label(info) }
    },confirmButton={ Pill("确认",true,yes) },dismissButton={ Pill("取消",false,no) })
}
internal data class Entry(val tab:Int=0,val text:String="",val image:Uri?=null)
@Composable internal fun SpaceScreen(entry:Entry,back:()->Unit,cards:()->Unit) {
    val ctx=LocalContext.current
    val store=remember { SpaceStore(ctx) }
    val active=remember { CardStore.active(ctx) }
    var tab by rememberSaveable { mutableIntStateOf(entry.tab) }
    var scene by remember { mutableIntStateOf(store.scene) }
    var rows by remember { mutableStateOf(store.items()) }
    var focus by remember { mutableStateOf(store.focus()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var image by rememberSaveable { mutableStateOf(entry.image) }
    var draft by rememberSaveable { mutableStateOf(entry.text) }
    var pending by remember { mutableStateOf(emptyList<String>()) }
    var yesterday by remember {mutableStateOf("")}
    var occasion by remember { mutableStateOf("") }
    var digest by remember { mutableStateOf(store.digest) }
    val date=now.day()
    LaunchedEffect(date,digest,tab,now/60000) {
        if(digest && tab==0) {
            val snapshot=now
            val brief=withContext(Dispatchers.IO) {
                val reminders=ReminderStore.load(ctx).pending.filter {it.at>=snapshot && it.at.day()==date}
                    .sortedBy {it.at}.map {
                        val hour=Instant.ofEpochMilli(it.at).atZone(ZoneId.systemDefault()).toLocalTime()
                        hour.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))+"   "+it.title
                    }
                val point=com.livetts.android.core.Companion.diary(ctx,active?.id)
                    .firstOrNull {it.startsWith(date.minusDays(1).toString())}?.substringAfter("\n","").orEmpty()
                // DS-14：今日简报加入「重要日子」（生日/纪念日/考试/面试/体检…，来自当前角色的事实记忆）
                val occ=DailyBriefing.line(com.livetts.android.core.Companion.facts(ctx,active?.id),date)
                Triple(reminders,point,occ)
            }
            pending=brief.first
            yesterday=brief.second
            occasion=brief.third
        }
    }
    LaunchedEffect(focus.end,tab) {
        while(isActive) {
            now=System.currentTimeMillis()
            if(focus.end>0 && now>=focus.end) {
                focus=store.focus(now)
                ctx.tip("专注完成，休息一下吧")
            }
            delay(if(tab==1 && focus.end>0) 1000 else 15000)
        }
    }
    val count=remember(rows,date) { rows.count { !it.note && !it.done && it.due.day()<=date } }
    val name=active?.name ?: "HK416"
    // 窄屏 / 大字号时把「专注」入口挪到标题下方一行，避免挤压「陪伴空间」标题导致截断。
    val narrowHeader=LocalConfiguration.current.screenWidthDp < 360 || LocalDensity.current.fontScale > 1.3f
    // 与 LivettsTheme 共用同一套 Material3 色板（primary/onSurface/onSurfaceVariant/outline… 全部对齐）。
    MaterialTheme(colorScheme=livettsMaterialColors) {
        Box(Modifier.fillMaxSize().background(P.background).safeDrawingPadding().imePadding(),contentAlignment=Alignment.TopCenter) {
            Column(Modifier.widthIn(max=760.dp).fillMaxSize().padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth().padding(top=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick=back) { Text("‹ 返回",fontSize=16.sp,maxLines=1) }
                    Text("陪伴空间",Modifier.weight(1f),fontSize=21.sp,fontWeight=FontWeight.Bold,color=ink,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(!narrowHeader && focus.active && tab!=1) Pill(if(focus.end==0L) "已暂停" else "专注 ${(focus.left(now)+59999)/60000} 分",true) {tab=1}
                }
                if(narrowHeader && focus.active && tab!=1) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                    Pill(if(focus.end==0L) "已暂停" else "专注 ${(focus.left(now)+59999)/60000} 分",true) {tab=1}
                }
                // 计划/笔记数据损坏时的恢复入口（数据健康时零占位）
                DataRecoveryBanner(store) { rows = it }
                // 页签改为自动换行的 FlowRow：以前 LazyRow 在 360dp 下把第 6 个「迁移」裁在屏幕外，用户看不到。
                FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    tabs.forEachIndexed { i,t -> TabPill(t,i==tab) {tab=i} }
                }
                val holder=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                holder.SaveableStateProvider(tab) {
                    when(tab) {
                        0 -> Plans(rows,date,draft,{draft=it},{store.save(it);rows=it}) {
                            Panel(sceneColor(scene)) {
                                Label("${date.monthValue} 月 ${date.dayOfMonth} 日   ·   星期${"一二三四五六日"[date.dayOfWeek.value-1]}",color=ink)
                                Label(if(digest) "截至今天  $count 项待办   ·   ${pending.size} 条待提醒" else "今天，先从一件小事开始",true)
                                if(digest) {
                                    if(occasion.isNotBlank()) Label(occasion,color=ink)
                                    pending.take(3).forEach {Label(it,color=ink)}
                                    if(yesterday.isNotBlank()) Label("昨天聊过  ·  "+yesterday)
                                }
                                TextButton(onClick={digest=!digest;store.digest=digest}) {
                                    Text(if(digest) "收起今日简报" else "显示今日简报",color=ink)
                                }
                            }
                        }
                        else -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=24.dp),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            when(tab) {
                                1 -> FocusPanel(focus,now,scene) {store.setFocus(it);focus=it;now=System.currentTimeMillis()}
                                2 -> Memories(active?.id,name)
                                3 -> Album(store,image) {image=it}
                                4 -> Scenes(name,scene,focus.active,cards) {store.scene=it;scene=it}
                                5 -> Transfer(store,active?.id,name,rows) {rows=store.items()}
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun FocusPanel(f:Focus,now:Long,scene:Int,save:(Focus)->Unit) {
    var stop by remember { mutableStateOf(false) }
    val sec=(f.left(now)+999)/1000
    Panel(sceneColor(scene)) {
        Label(if(!f.active) "选一段不被打扰的时间" else if(f.end>0) "正在专注" else "已暂停",true)
        Text(if(f.active) "%02d:%02d".format(sec/60,sec%60) else "专注时光",fontSize=40.sp,color=ink,fontWeight=FontWeight.Bold)
        Line {
            if(!f.active) listOf(5,25,45).forEach { min ->
                Pill("$min 分钟",min==25) {save(Focus(System.currentTimeMillis()+min*60000L,0,f.sessions))}
            } else {
                Pill(if(f.end>0) "暂停" else "继续",true) { save(f.toggle(System.currentTimeMillis())) }
                Pill("提前结束") {stop=true}
            }
        }
        Label("已完成 ${f.sessions} 次  ·  退出后继续计时，回到应用查看")
    }
    if(stop && f.active) Confirm("提前结束？","这次不会计入完成次数。",{stop=false}) {
        save(Focus(sessions=f.tick(System.currentTimeMillis()).sessions));stop=false
    }
}
