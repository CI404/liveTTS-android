package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.card
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Live2dHintTest {

    @Test
    fun emptyAndMalformedInputsAreNotPresent() {
        for (raw in listOf(null, "", "   ", "not json", "[]", "null", "{}")) {
            val h = Live2dHint.parse(raw)
            assertEquals(Live2dHint.EMPTY, h)
            assertFalse("raw=$raw should not be present", h.present)
        }
    }

    @Test
    fun fullHintParsesAndNormalizes() {
        val raw = """
            {"names":[" HK416 ","","416","HK416","  ","２Ｂ"], 
             "motionGroups":[" TapHead","Idle","TapHead"," "],
             "paramSig":" sha1:AbC ","textureCount":2,
             "preferredModelId":" hk416_full ","unknown":{"x":1}}
        """.trimIndent()
        val h = Live2dHint.parse(raw)
        assertEquals(listOf("HK416", "416", "２Ｂ"), h.names)
        assertEquals(listOf("TapHead", "Idle"), h.motionGroups)
        assertEquals("sha1:AbC", h.paramSig)
        assertEquals(2, h.textureCount)
        assertEquals("hk416_full", h.preferredModelId)
        assertTrue(h.present)
    }

    @Test
    fun anySingleFieldMakesPresent() {
        assertTrue(Live2dHint.parse("""{"names":["x"]}""").present)
        assertTrue(Live2dHint.parse("""{"motionGroups":["Idle"]}""").present)
        assertTrue(Live2dHint.parse("""{"paramSig":"sha1:0"}""").present)
        assertTrue(Live2dHint.parse("""{"textureCount":1}""").present)
        assertTrue(Live2dHint.parse("""{"preferredModelId":"m"}""").present)
        assertFalse(Live2dHint.parse("""{"names":[],"motionGroups":["  "],"paramSig":" ","textureCount":0,"preferredModelId":""}""").present)
    }

    @Test
    fun illegalTextureCountBecomesZero() {
        fun tc(value: Any?): Int {
            val o = JSONObject()
            if (value != null) o.put("textureCount", value)
            return Live2dHint.fromJson(o).textureCount
        }
        assertEquals(0, tc("2"))
        assertEquals(0, tc(-1))
        assertEquals(0, tc(0))
        assertEquals(0, tc(JSONObject.NULL))
        assertEquals(0, tc(true))
        assertEquals(0, tc(""))
        assertEquals(1, tc(1.9))
        assertEquals(3, tc(3))
        assertTrue(tc(1e20) > 0)
    }

    @Test
    fun wrongFieldTypesAreIgnored() {
        val raw = """{"names":"HK416","motionGroups":{"Idle":1},"paramSig":123,
            "preferredModelId":["m"],"textureCount":{"n":2}}"""
        val h = Live2dHint.parse(raw)
        assertEquals(Live2dHint.EMPTY, h)
        assertFalse(h.present)
    }

    @Test
    fun fromJsonHandlesNullAndEmptyObject() {
        assertEquals(Live2dHint.EMPTY, Live2dHint.fromJson(null))
        assertEquals(Live2dHint.EMPTY, Live2dHint.fromJson(JSONObject()))
    }

    @Test
    fun cardPropertyParsesRawJsonWithoutChangingIt() {
        val raw = """{"names":["HK416"],"preferredModelId":"hk416_full","textureCount":2}"""
        val c = card(id = "hk416", name = "HK416", live2dHint = raw)
        assertEquals(raw, c.live2dHint)
        assertEquals(Live2dHint.parse(raw), c.live2dHintParsed)
        assertEquals(listOf("HK416"), c.live2dHintParsed.names)
        assertTrue(c.live2dHintParsed.present)
        assertFalse(card(live2dHint = null).live2dHintParsed.present)
        assertFalse(card(live2dHint = "{bad").live2dHintParsed.present)
    }
}
