package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.card
import com.livetts.android.core.live2d.Live2DTestFixtures.model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Live2DAvatarTest {

    @Test
    fun nullCardResolvesToNone() {
        assertEquals(AvatarTarget.None, resolveAvatar(null, null, listOf(model("m1"))))
        assertEquals(
            AvatarTarget.None,
            resolveAvatar(null, Live2DTestFixtures.binding("m1", source = "user", confirmed = true), listOf(model("m1"))),
        )
    }

    @Test
    fun embeddedCardModelBeatsAnyBinding() {
        val c = card(id = "hk416", live2dEntry = "live2d/x.model3.json")
        val binding = Live2DTestFixtures.binding("m1", source = "user", confirmed = true)
        val t = resolveAvatar(c, binding, listOf(model("m1", entry = "m1.model3.json")))
        assertTrue(t is AvatarTarget.Embedded)
        t as AvatarTarget.Embedded
        assertEquals("hk416", t.cardId)
        assertEquals("live2d/x.model3.json", t.entry)
        // 即使绑定的模型不存在也仍是 Embedded
        assertTrue(resolveAvatar(c, binding, emptyList()) is AvatarTarget.Embedded)
        // 没有绑定也是 Embedded
        assertTrue(resolveAvatar(c, null, emptyList()) is AvatarTarget.Embedded)
        // 空白 entry 视为没有内嵌
        val blank = card(id = "c", live2dEntry = "   ")
        assertEquals(AvatarTarget.None, resolveAvatar(blank, null, emptyList()))
    }

    @Test
    fun externalBindingUsesEntryAndMarksPendingWhenUnconfirmed() {
        val c = card(id = "hk416", live2dEntry = null)
        val models = listOf(model("m1", name = "M1", entry = "m1.model3.json"))

        val user = Live2DTestFixtures.binding("m1", source = "user", confirmed = true, basis = listOf("user"))
        val tu = resolveAvatar(c, user, models)
        assertTrue(tu is AvatarTarget.External)
        tu as AvatarTarget.External
        assertEquals("m1", tu.modelId)
        assertEquals("m1.model3.json", tu.entry)
        assertEquals(user, tu.binding)
        assertFalse(tu.pendingConfirmation)

        for ((source, confirmed) in listOf("auto" to false, "packager" to false, "packager" to true)) {
            val b = Live2DTestFixtures.binding("m1", source = source, confirmed = confirmed)
            val t = resolveAvatar(c, b, models) as AvatarTarget.External
            assertEquals("m1", t.modelId)
            assertEquals(!confirmed, t.pendingConfirmation)
        }
    }

    @Test
    fun missingBindingModelOrNoBindingResolvesToNone() {
        val c = card(id = "hk416")
        assertTrue(resolveAvatar(c, null, listOf(model("m1"))) is AvatarTarget.None)
        val dangling = Live2DTestFixtures.binding("m_gone", source = "user", confirmed = true)
        assertTrue(resolveAvatar(c, dangling, listOf(model("m1"))) is AvatarTarget.None)
        assertTrue(resolveAvatar(c, dangling, emptyList()) is AvatarTarget.None)
    }
}
