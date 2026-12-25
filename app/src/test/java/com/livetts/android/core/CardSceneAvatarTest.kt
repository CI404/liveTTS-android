package com.livetts.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 场景外观（PMX/glTF/GLB/Spine）启用条件：类型受支持且模型/入口文件真实存在于卡内。 */
class CardSceneAvatarTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test fun supportedTypeOnlyWhenModelFileExistsInsideCard() {
        val dir = tmp.newFolder("card")
        File(dir, "pmx").mkdirs()
        File(dir, "pmx/x.pmx").writeBytes(ByteArray(4))
        File(dir, "spine").mkdirs()
        assertEquals("pmx", CardStore.sceneAvatarType(dir, "pmx", "pmx/x.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", "pmx/missing.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", null))
        assertNull(CardStore.sceneAvatarType(dir, "image", "pmx/x.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, null, "pmx/x.pmx"))
        // 目录不是文件。
        assertNull(CardStore.sceneAvatarType(dir, "spine", "spine"))
    }

    @Test fun traversalAndAbsolutePathsAreRejected() {
        val dir = tmp.newFolder("card")
        tmp.newFolder("outside").also { File(it, "x.pmx").writeBytes(ByteArray(4)) }
        assertNull(CardStore.sceneAvatarType(dir, "pmx", "../outside/x.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", "pmx/../../outside/x.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", File(tmp.root, "outside/x.pmx").absolutePath))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", "..\\outside\\x.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", "/x.pmx"))
        assertNull(CardStore.sceneAvatarType(dir, "pmx", "."))
    }
}
