package com.livetts.android

import com.livetts.android.core.CloudChat
import com.livetts.android.core.CloudProfile
import com.livetts.android.space.*
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator
import java.time.LocalDate

class ParityTest {
    private val url="https://example.invalid/v1"
    private val old=CloudChat.profile(url,"chat-test","fake-test-token")
    private val date=LocalDate.of(2026,12,28)
    private val task=Item("整理",date.time())
    @Test fun encryptedProfileRoundTrip() {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val bytes=CloudProfile.encrypt(old,key)
        val next=CloudProfile.decrypt(bytes,key)
        assertEquals(old.endpoint,next.endpoint)
        assertEquals(old.model,next.model)
        assertEquals(old.token,next.token)
        assertFalse(bytes.decodeToString().contains(old.token))
        bytes[15]=(bytes[15]+1).toByte()
        assertTrue(runCatching {CloudProfile.decrypt(bytes,key)}.isFailure)
    }
    @Test fun endpointChangeRequiresExplicitKey() {
        val other="https://another.invalid/api"
        assertTrue(runCatching {CloudChat.resolve(old,other,"a","",true)}.isFailure)
        assertEquals("",CloudChat.resolve(old,other,"a","",false).token)
        assertEquals(old.token,CloudChat.resolve(old,url,"b","",true).token)
        assertTrue(runCatching {CloudChat.profile(url,"a","foo\nbar")}.isFailure)
        assertTrue(runCatching {CloudChat.profile("http://example.invalid","a","")}.isFailure)
    }
    @Test fun harmonyPlans() {
        val json="""{"schema":"livetts.companion/1","items":[{"id":"123-0","kind":"task","done":false,"title":"整理","due":123}]}"""
        assertEquals("整理",Book.decode(json).single().title)
        val rows=listOf(task,task.copy(id="n",kind="note"),task.copy(id="d",done=true))
        assertEquals(rows,Book.decode(Book.encode(rows)))
        assertEquals(listOf(2,1,1,1),Filter.entries.map {Book.view(rows,it,date,"整理").size})
        assertEquals(listOf("写字","画画"),Book.split("写字、画画然后写字"))
        assertTrue(runCatching {Book.decode(Book.encode(rows+task))}.isFailure)
        assertTrue(runCatching {Book.decode(json.replace("false","0"))}.isFailure)
    }
    @Test fun duplicateAndStaleEdits() {
        val next=task.copy(id="next",due=date.plusDays(1).time())
        assertTrue(runCatching { Book.change(listOf(task,next),task,next.copy(id=task.id)) }.isFailure)
        assertTrue(runCatching { Book.change(emptyList(),task,null) }.isFailure)
        assertTrue(runCatching { Book.add(List(300){task},listOf(next)) }.isFailure)
    }
    @Test fun focusSettlesOnce() {
        val f=Focus(end=100).toggle(70)
        assertEquals(30L,f.left(200))
        val r=f.toggle(200)
        assertEquals(1,r.tick(230).tick(240).sessions)
        assertEquals(0,r.tick(229).sessions)
    }
    @Test fun sensitiveTextIsNotPortable() {
        for(s in listOf("我的密 碼","验-证-码","ｐａｓｓｗｏｒｄ","API Key","銀行卡","1234567890")) assertFalse(Facts.valid(s))
        assertTrue(Facts.valid("我的生日是六月一日"))
    }
      @Test fun memoryStaysWithCard() {
          val fact=Fact("喜欢茶",true)
          val raw=Facts.encode("a",listOf(fact))
          assertEquals(fact.copy(source="import"),Facts.decode("a",raw).single())
          assertTrue(runCatching {Facts.decode("b",raw)}.isFailure)
          assertTrue(runCatching {Facts.decode("a",raw.replace("喜欢茶","密码"))}.isFailure)
          assertTrue(Facts.merge(listOf(fact),listOf(fact.text)+(1..41).map {it.toString()}).contains(fact))
      }
      @Test fun completeTitleIncludesCornerBrackets() {
          assertTrue(Facts.isCompleteTitle("『星野爱』"))
          assertTrue(Facts.isCompleteTitle("《少女前线》"))
          assertTrue(Facts.isCompleteTitle("「生日」"))
          assertTrue(Facts.isCompleteTitle("“笔记”"))
          assertFalse(Facts.isCompleteTitle("『星野爱」"))
          assertFalse(Facts.isCompleteTitle("他『喜欢』茶"))
      }
      @Test fun diaryAndDayRejectOutOfRangeDates() {
          assertNull(Long.MAX_VALUE.safeDay())
          assertNull((-1L).safeDay())
          assertTrue(date.validDay())
          assertFalse(LocalDate.of(1969,12,31).validDay())
          assertTrue(runCatching { LocalDate.parse("2026-02-30") }.isFailure)
      }
  }
