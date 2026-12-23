package com.livetts.android.core.live2d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 库根选择：外部目录真的可读写才用它，否则回落私有目录（模拟「外部目录存在但不可写」）。
 */
class Live2DRootTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun externalUsableIsChosenAndCreated() {
        val base = tmp.newFolder("ext")
        val priv = tmp.newFolder("priv")
        val (dir, external) = Live2DRoot.choose(base, priv)
        assertTrue(external)
        assertEquals(File(base, "live2d"), dir)
        assertTrue(dir.isDirectory)
        // 探针文件必须清掉，不能把垃圾留在模型库里
        assertEquals(0, dir.listFiles()?.count { it.name.startsWith(".probe-") } ?: 0)
    }

    @Test
    fun nullExternalFallsBackToPrivate() {
        val priv = tmp.newFolder("priv")
        val (dir, external) = Live2DRoot.choose(null, priv)
        assertFalse(external)
        assertEquals(File(priv, "live2d"), dir)
        assertTrue(dir.isDirectory)
        assertFalse(File(priv, "live2d").listFiles()?.any { it.name.startsWith(".probe-") } ?: false)
    }

    @Test
    fun externalPathOccupiedByFileFallsBackToPrivate() {
        val base = tmp.newFolder("ext")
        // <ext>/live2d 是一个普通文件 → 不能 mkdir → 不可用
        File(base, "live2d").writeText("not a dir")
        val priv = tmp.newFolder("priv")
        val (dir, external) = Live2DRoot.choose(base, priv)
        assertFalse(external)
        assertEquals(File(priv, "live2d"), dir)
        assertTrue(dir.isDirectory)
    }

    @Test
    fun unusableExternalBaseFallsBackToPrivate() {
        val blocker = tmp.newFile("blocker")
        // base 是个普通文件 → base/live2d 无法创建
        val priv = tmp.newFolder("priv")
        val (dir, external) = Live2DRoot.choose(blocker, priv)
        assertFalse(external)
        assertEquals(File(priv, "live2d"), dir)
    }

    @Test
    fun isUsableDirRejectsRegularFile() {
        val f = tmp.newFile("plain.txt")
        assertFalse(Live2DRoot.isUsableDir(f))
    }
}
