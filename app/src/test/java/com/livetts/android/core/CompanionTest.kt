package com.livetts.android.core

import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

class CompanionTest {
    @Test fun streaming() {
        val stream = ": ping\r\ndata: {\"choices\":[\r\ndata: {\"delta\":{\"content\":\"テスト\"}}]}\r\n\r\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"|||測試\"}}]}\n\ndata: [DONE]\n\n"
        val src = stream.byteInputStream()
        val single = object : InputStream() {
            override fun read() = src.read()
            override fun read(b: ByteArray, off: Int, len: Int) = src.read(b,off,minOf(1,len))
        }
        val partial = mutableListOf<String>()
        val result = CloudChat.parse(BufferedReader(InputStreamReader(single,Charsets.UTF_8),1),true) { partial.add(it) }
        assertEquals("テスト|||測試",result)
        assertEquals(listOf("テスト",result),partial)
    }
    @Test fun nonStreaming() {
        val text = """{"choices":[{"message":{"content":"你好"}}]}"""
        assertEquals("你好",CloudChat.parse(text.reader().buffered(),false){})
    }
    @Test fun malformedAndEmptyRepliesFail() {
        listOf("data: [DONE]", "data: bad", "data: {\"error\":{}}").forEach {
            assertTrue(runCatching { CloudChat.parse(it.reader().buffered(),true){} }.isFailure)
        }
    }
    @Test fun addresses() {
        val base = "https://example.org/v1"
        assertEquals("$base/chat/completions", CloudChat.endpoint("$base/"))
        assertEquals("$base/chat/completions", CloudChat.endpoint("$base/chat/completions"))
        listOf("http://example.org", "https://a:b@example.org", "$base?key=value").forEach {
            assertTrue(runCatching { CloudChat.endpoint(it) }.isFailure)
        }
    }
    @Test fun notes() {
        val notes = (1..50).joinToString("\n") { "item $it" }+"\nitem 50"
        assertEquals("item 11", Companion.normalize(notes).lines().first())
        assertEquals(40,Companion.normalize(notes).lines().size)
        assertEquals(60,Companion.normalize("字".repeat(90)).length)
    }
    @Test fun quiet() {
        for (hour in 0..23) assertEquals(hour in 7..21, Companion.period(hour)!=null)
        assertEquals(3,(0..23).mapNotNull { Companion.period(it) }.distinct().size)
    }
    @Test fun tools() {
        assertEquals("0.3", Companion.calculate("计算 0.1 + 0.2"))
        assertEquals("-9", Companion.calculate("3×-3"))
        assertEquals("不能除以零",Companion.calculate("2/0"))
        assertNull(Companion.calculate("给我讲个故事"))
    }
    @Test fun formats() {
        for (type in listOf("pmx","spine","gltf","glb")) {
            val m = CardStore.parseManifest("""{"format":"lcard","id":"demo","version":3,"name":"Demo","contents":{"anim":{"type":"$type","model":"a/model"},"voice":{"dir":"custom"}}}""")
            assertEquals(type,m.avatarType)
            assertEquals("a/model",m.avatarPath)
            assertEquals("custom",m.voicePath)
        }
    }
}
