package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.tempDir
import com.livetts.android.core.live2d.Live2DTestFixtures.write
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VirtualLive2DTest {

    @Test
    fun safeModelIdFollowsRegexAndDotsRules() {
        for (ok in listOf("a", "A_Z-0.9", "a".repeat(64), "hk416_full", ".hidden")) {
            assertTrue("应合法：$ok", VirtualLive2D.isSafeModelId(ok))
        }
        for (bad in listOf("", ".", "..", "a".repeat(65), "a/b", "a\\b", "a b", "模型", "a:b", "a*b", "a%b", "a\nb")) {
            assertFalse("应非法：$bad", VirtualLive2D.isSafeModelId(bad))
        }
    }

    @Test
    fun resolveMapsTopLevelAndNestedFilesUnderRoot() {
        val root = tempDir("virt")
        val dir = File(root, "m1")
        write(File(dir, "m1.model3.json"), "{}")
        write(File(dir, "textures/tex 0.png"), "png")

        val top = VirtualLive2D.resolve(root, listOf("m1", "m1.model3.json"))
        assertTrue(top is VirtualLive2D.Resolved.Allowed)
        top as VirtualLive2D.Resolved.Allowed
        assertEquals("m1", top.modelId)
        assertEquals("m1.model3.json", top.relativePath)
        assertEquals(File(dir, "m1.model3.json").canonicalPath, top.target.path)
        assertTrue(top.target.isFile)

        val nested = VirtualLive2D.resolve(root, listOf("m1", "textures", "tex 0.png"))
        assertTrue(nested is VirtualLive2D.Resolved.Allowed)
        assertEquals("textures/tex 0.png", (nested as VirtualLive2D.Resolved.Allowed).relativePath)
        assertTrue(nested.target.isFile)
    }

    @Test
    fun resolveRejectsEmptyBadIdsAndTraversalSegments() {
        val root = tempDir("virt-bad")
        File(root, "m1").mkdirs()
        val bad = listOf(
            emptyList(),
            listOf("m1"),
            listOf("", "a.json"),
            listOf("../evil", "a.json"),
            listOf("a/b", "x.json"),
            listOf("a\\b", "x.json"),
            listOf(".", "x.json"),
            listOf("..", "x.json"),
            listOf("m1", ".."),
            listOf("m1", "."),
            listOf("m1", ""),
            listOf("m1", "..", "outside.txt"),
            listOf("m1", ".", "hidden.json"),
            listOf("m1", "a//b.json"),
            listOf("m1", "a\\b.json"),
            listOf("m1", "/etc/passwd"),
            listOf("m1", "x\u0000y"),
            listOf("m1", "..\\evil"),
            listOf("m1", "bad\nname"),
        )
        for (segments in bad) {
            val r = VirtualLive2D.resolve(root, segments)
            assertTrue("应拒绝：$segments", r is VirtualLive2D.Resolved.Rejected)
        }
    }

    @Test
    fun resolveRejectsSymlinkedModelDirEscapingRoot() {
        val root = tempDir("virt-link-root")
        val outside = tempDir("virt-link-outside")
        write(File(outside, "secret.txt"), "secret")
        val link = File(root, "m1").toPath()
        val created = runCatching {
            Files.createSymbolicLink(link, outside.toPath())
        }.isSuccess
        if (!created) return // Windows 无权限创建符号链接时跳过此场景（不改变其他安全校验）
        val r = VirtualLive2D.resolve(root, listOf("m1", "secret.txt"))
        assertTrue(r is VirtualLive2D.Resolved.Rejected)
        assertTrue((r as VirtualLive2D.Resolved.Rejected).reason.contains("escapes"))
    }

    @Test
    fun buildUrlProducesVirtualHostUrlAndEncodesEntry() {
        assertEquals(
            "https://livetts.live2d/m1/m1.model3.json",
            VirtualLive2D.buildUrl("m1", "m1.model3.json"),
        )
        assertEquals(
            "https://livetts.live2d/m1/a/b.json",
            VirtualLive2D.buildUrl("m1", "a/b.json"),
        )
        val space = VirtualLive2D.buildUrl("m1", "my model.model3.json")
        assertEquals("https://livetts.live2d/m1/my%20model.model3.json", space)
        val unicode = VirtualLive2D.buildUrl("m1", "模型.json")
        assertNotNull(unicode)
        assertTrue(unicode!!.startsWith("https://livetts.live2d/m1/"))
        assertFalse(unicode.contains("模型"))
    }

    @Test
    fun buildUrlRejectsInvalidModelIdOrEntry() {
        for (badId in listOf("", ".", "..", "a/b", "a".repeat(65), "bad id", "../x")) {
            assertNull("modelId=$badId", VirtualLive2D.buildUrl(badId, "a.model3.json"))
        }
        for (badEntry in listOf("", "   ", "/abs.model3.json", "\\abs", "../evil.model3.json", "a/../../evil", "a//b.json", "a/./b.json", "a\\b.json", "a/\u0000b")) {
            assertNull("entry=$badEntry", VirtualLive2D.buildUrl("m1", badEntry))
        }
    }

    @Test
    fun urlPrefixAndHostConstants() {
        assertEquals("livetts.live2d", VirtualLive2D.HOST)
        assertEquals("https://livetts.live2d/", VirtualLive2D.URL_PREFIX)
    }
}
