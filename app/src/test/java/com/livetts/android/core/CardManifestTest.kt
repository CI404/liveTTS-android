package com.livetts.android.core

import org.junit.Assert.*
import org.junit.Test

class CardManifestTest {
    private fun parse(version: Int, fields: String = "", contents: String = "") = CardStore.parseManifest(
        """{"format":"lcard","version":$version,"id":"test","name":"Test",$fields"contents":{$contents}}""")
    @Test fun legacyCardsDefaultToJapanese() {
        for (v in 1..2) assertEquals("ja", parse(v).language)
        assertEquals("live2d/a.model3.json", parse(1, contents = """"live2d":{"entry":"live2d/a.model3.json"}""").live2dPath)
    }
    @Test fun v3OptionalVoiceAndHints() {
        val m = parse(3, """"language":"zh",""", """"live2dHint":{"names":["x"]},"anim":{"type":"pmx","model":"x.pmx"},"voice":{"dir":"vits"}""")
        assertEquals("zh", m.language); assertEquals("vits", m.voiceDir)
        assertNotNull(m.anim); assertNotNull(m.live2dHint); assertNull(m.live2dPath)
        assertNull(parse(3).voice)
    }
    @Test fun viewHintAndNonLive2dAvatar() {
        val m = parse(2, contents = """"avatar":{"type":"pmx","entry":"a.pmx","viewHint":"full"}""")
        assertEquals("full", m.viewHint); assertNull(m.live2dPath); assertNotNull(m.anim)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectInvalidLanguage() { parse(3, """"language":"xx",""") }
    @Test(expected = IllegalArgumentException::class) fun rejectUnsafeVoicePath() { parse(3, contents = """"voice":{"dir":"../outside"}""") }
}
