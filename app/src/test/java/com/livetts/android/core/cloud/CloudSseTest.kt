package com.livetts.android.core.cloud

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudSseTest {

    private fun contentSse(text: String, event: String = "message"): String {
        val json = JSONObject().put(
            "choices",
            JSONArray().put(JSONObject().put("delta", JSONObject().put("content", text))),
        )
        return "event: $event\ndata: $json\n\n"
    }

    private fun toolSse(
        index: Int,
        id: String? = null,
        name: String? = null,
        args: String? = null,
        type: String? = null,
    ): String {
        val fn = JSONObject()
        if (name != null) fn.put("name", name)
        if (args != null) fn.put("arguments", args)
        val tc = JSONObject().put("index", index).put("function", fn)
        if (id != null) tc.put("id", id)
        if (type != null) tc.put("type", type)
        val json = JSONObject().put(
            "choices",
            JSONArray().put(JSONObject().put("delta", JSONObject().put("tool_calls", JSONArray().put(tc)))),
        )
        return "data: $json\n\n"
    }

    @Test
    fun contentAcrossChunksIsJoined() {
        val parser = CloudSseParser()
        assertTrue(parser.feed("data: {\"choices\":[{\"delta\":{\"content\":\"こん").isEmpty())
        val evs = parser.feed("にちは。\"}}]}\n\n")
        assertEquals(1, evs.size)
        val d = parseSseData(evs[0])
        assertFalse(d.done)
        assertEquals("こんにちは。", d.content)
        assertEquals("", d.error)
        assertTrue(d.toolCalls.isEmpty())
    }

    @Test
    fun handlesCrlfLoneCrAndSplitCrlf() {
        val parser = CloudSseParser()
        val e1 = parser.feed("data: a\r\n\r\n")
        assertEquals(listOf("a"), e1.map { it.data })
        val e2 = parser.feed("data: b\r\rdata: c\n\n")
        assertEquals(listOf("b", "c"), e2.map { it.data })
        // \r\n 被 chunk 切在中间，不能误判成两个换行
        val p2 = CloudSseParser()
        assertTrue(p2.feed("data: split\r\n\r").isEmpty())
        val evs = p2.feed("\ndata: next\r\n\r\n")
        assertEquals(listOf("split", "next"), evs.map { it.data })
    }

    @Test
    fun multilineDataCommentsAndHeartbeats() {
        val parser = CloudSseParser()
        val evs = parser.feed(": keep-alive\n\nevent: message\ndata: line1\ndata: line2\n:id\n\ndata:{\"choices\":[]}\n\n")
        assertEquals(2, evs.size)
        assertEquals("line1\nline2", evs[0].data)
        assertTrue(parseSseData(evs[1]).content.isEmpty())
        assertTrue(parseSseData(evs[1]).error.isEmpty())
    }

    @Test
    fun doneEventStopsStream() {
        val parser = CloudSseParser()
        val evs = parser.feed("data: [DONE]\n\n")
        assertEquals(1, evs.size)
        val d = parseSseData(evs[0])
        assertTrue(d.done)
        assertEquals("", d.content)
        assertEquals("", d.error)
    }

    @Test
    fun errorEventAndJsonErrorAreMapped() {
        val parser = CloudSseParser()
        val evs = parser.feed("event: error\ndata: upstream exploded\n\n")
        val d = parseSseData(evs[0])
        assertEquals("upstream exploded", d.error)
        assertFalse(d.done)

        val jsonErr = JSONObject().put("error", JSONObject().put("message", "invalid api key")).toString()
        val d2 = parseSseData(SseEvent("message", jsonErr))
        assertEquals("invalid api key", d2.error)
        val d3 = parseSseData(SseEvent("message", "{\"error\":\"quota exceeded\"}"))
        assertEquals("quota exceeded", d3.error)
        val d4 = parseSseData(SseEvent("error", ""))
        assertEquals("error-event", d4.error)
    }

    @Test
    fun nonJsonDataIsIgnoredAsHeartbeat() {
        val d = parseSseData(SseEvent("message", "ping"))
        assertFalse(d.done)
        assertEquals("", d.error)
        assertEquals("", d.content)
        assertTrue(d.toolCalls.isEmpty())
        val d2 = parseSseData(SseEvent("message", "not json {"))
        assertEquals("", d2.error)
    }

    @Test
    fun toolCallDeltasMergeByIndexAcrossChunks() {
        val parser = CloudSseParser()
        val acc = ArrayList<CloudToolCall>()
        val stream = toolSse(0, id = "call_1", name = "weather", args = "{\"ci", type = "function") +
            toolSse(0, args = "ty\":\"北") +
            toolSse(0, args = "京\"}") +
            toolSse(1, id = "call_2", name = "calc", args = "{\"expr\":\"1+2\"}") +
            "data: [DONE]\n\n"
        // 一次只喂 5 个字符，覆盖跨 chunk 的 data/tool_calls 增量
        var i = 0
        while (i < stream.length) {
            val end = minOf(stream.length, i + 5)
            for (ev in parser.feed(stream.substring(i, end))) {
                val d = parseSseData(ev)
                if (d.done) continue
                for (tc in d.toolCalls) mergeToolCallDelta(acc, tc)
            }
            i = end
        }
        for (ev in parser.flush()) {
            for (tc in parseSseData(ev).toolCalls) mergeToolCallDelta(acc, tc)
        }
        assertEquals(2, acc.size)
        assertEquals("call_1", acc[0].id)
        assertEquals("function", acc[0].type)
        assertEquals("weather", acc[0].name)
        assertEquals("{\"city\":\"北京\"}", acc[0].arguments)
        assertEquals("call_2", acc[1].id)
        assertEquals("calc", acc[1].name)
        assertEquals("{\"expr\":\"1+2\"}", acc[1].arguments)
    }

    @Test
    fun toolNameAndIdTakeNonEmptyValues() {
        val acc = ArrayList<CloudToolCall>()
        mergeToolCallDelta(acc, CloudToolCallDelta(index = 0, id = "call_1", name = "weather", arguments = "{"))
        mergeToolCallDelta(acc, CloudToolCallDelta(index = 0, id = "", name = "", arguments = "}"))
        mergeToolCallDelta(acc, CloudToolCallDelta(index = 0, id = "call_other", name = "other", arguments = ""))
        assertEquals(1, acc.size)
        assertEquals("call_other", acc[0].id)
        assertEquals("other", acc[0].name)
        assertEquals("{}", acc[0].arguments)
    }

    @Test
    fun toolIndexOutOfOrderAndMissingIndex() {
        val acc = ArrayList<CloudToolCall>()
        mergeToolCallDelta(acc, CloudToolCallDelta(index = 2, id = "c3", name = "unit", arguments = "{}"))
        mergeToolCallDelta(acc, CloudToolCallDelta(index = 0, id = "c1", name = "time", arguments = "{}"))
        mergeToolCallDelta(acc, CloudToolCallDelta(index = null, id = "c4", name = "calc", arguments = "{}"))
        assertEquals(4, acc.size)
        assertEquals("c1", acc[0].id)
        assertEquals("", acc[1].id)
        assertEquals("c3", acc[2].id)
        assertEquals("c4", acc[3].id)
        // 越界 index 收敛到 32
        val big = ArrayList<CloudToolCall>()
        mergeToolCallDelta(big, CloudToolCallDelta(index = 999, id = "x", name = "time", arguments = "{}"))
        assertEquals(33, big.size)
        assertEquals("x", big[32].id)
    }

    @Test
    fun messageStyleChunkAndNonStreamJsonFallback() {
        val msgJson = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject()
                        .put("content", "やあ。|||嗨。")
                        .put(
                            "tool_calls",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "call_9")
                                    .put("type", "function")
                                    .put(
                                        "function",
                                        JSONObject().put("name", "time").put("arguments", "{}"),
                                    ),
                            ),
                        ),
                ),
            ),
        ).toString()
        // message 风格（非 delta）
        val d = parseSseData(SseEvent("message", msgJson))
        assertEquals("やあ。|||嗨。", d.content)
        assertEquals(1, d.toolCalls.size)
        assertEquals(0, d.toolCalls[0].index)
        assertEquals("time", d.toolCalls[0].name)
        // 整包 JSON 兜底
        val comp = parseNonStreamCompletion(msgJson)
        assertNotNull(comp)
        assertEquals("やあ。|||嗨。", comp!!.content)
        assertEquals(1, comp.toolCalls.size)
        assertEquals("call_9", comp.toolCalls[0].id)
        assertEquals("{}", comp.toolCalls[0].arguments)
        assertEquals("やあ。|||嗨。", extractNonStreamContent(msgJson))
        val calls = extractNonStreamToolCalls(msgJson)
        assertEquals(1, calls.size)
        assertEquals("time", calls[0].name)
        assertNull(parseNonStreamCompletion("data: not json"))
        assertTrue(looksLikeNonStreamJson("  \n{\"choices\":[]}"))
        assertTrue(looksLikeNonStreamJson("\uFEFF[]"))
        assertFalse(looksLikeNonStreamJson("data: {}"))
        assertFalse(looksLikeNonStreamJson("event: message"))
        // 非流式 error
        val err = parseNonStreamCompletion("{\"error\":{\"message\":\"bad request\"}}")
        assertNotNull(err)
        assertEquals("bad request", err!!.error)
    }

    @Test
    fun flushEmitsTrailingEventWithoutBlankLine() {
        val parser = CloudSseParser()
        assertTrue(parser.feed("data: tail").isEmpty())
        val evs = parser.flush()
        assertEquals(1, evs.size)
        assertEquals("tail", evs[0].data)
        assertTrue(parser.flush().isEmpty())
    }

    @Test
    fun emptyDataAndEventDefaults() {
        val parser = CloudSseParser()
        val evs = parser.feed("data:\n\ndata\n\n")
        assertEquals(2, evs.size)
        assertEquals("", evs[0].data)
        assertEquals("message", evs[0].event)
        assertEquals("", evs[1].data)
    }
}
