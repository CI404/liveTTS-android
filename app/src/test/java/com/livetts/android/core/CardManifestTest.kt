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

    @Test fun sceneAvatarTypeFromAnimOrAvatarLeavesLive2dAlone() {
        val pmx = parse(3, contents = """"anim":{"type":"PMX","model":"pmx/x.pmx"}""")
        assertEquals("pmx", pmx.avatarType); assertEquals("pmx/x.pmx", pmx.avatarPath); assertNull(pmx.live2dPath)
        val gltf = parse(3, contents = """"avatar":{"type":"gltf","entry":"avatar/a.gltf"}""")
        assertEquals("gltf", gltf.avatarType); assertEquals("avatar/a.gltf", gltf.avatarPath); assertNull(gltf.live2dPath)
        assertEquals("spine", parse(2, contents = """"anim":{"type":"spine","model":"spine/s.json"}""").avatarType)
        assertEquals("glb", parse(3, contents = """"anim":{"type":"glb","model":"a.glb"}""").avatarType)
        // 普通 Live2D 卡（v1/v2/v3）不受影响：avatarType 为空，live2dPath 照旧解析。
        val live2d = parse(2, contents = """"avatar":{"type":"live2d","entry":"live2d/a.model3.json"}""")
        assertNull(live2d.avatarType); assertEquals("live2d/a.model3.json", live2d.live2dPath)
        val legacy = parse(1, contents = """"live2d":{"entry":"live2d/old.model3.json"}""")
        assertNull(legacy.avatarType); assertEquals("live2d/old.model3.json", legacy.live2dPath)
        // image / 未知类型不走多引擎场景；不安全路径不算可用的场景入口。
        assertNull(parse(3, contents = """"anim":{"type":"image","model":"a.png"}""").avatarType)
        val unsafe = parse(3, contents = """"anim":{"type":"pmx","model":"../escape.pmx"}""")
        assertEquals("pmx", unsafe.avatarType); assertNull(unsafe.avatarPath)
    }
}
