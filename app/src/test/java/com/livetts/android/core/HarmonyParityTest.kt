package com.livetts.android.core

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.zip.*

class HarmonyParityTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun manifest(version: Int, contents: String) = CardStore.parseManifest(
        """{"format":"lcard","version":$version,"id":"sample","name":"Sample","contents":$contents}""")
    @Test fun legacyModels() {
        assertEquals("a", manifest(1, """{"live2d":{"entry":"a"}}""").live2dPath)
        assertEquals("b", manifest(2, """{"avatar":{"type":"live2d","entry":"b"}}""").live2dPath)
        assertNull(manifest(2, """{"avatar":{"type":"pmx","entry":"b"}}""").live2dPath)
    }
    @Test fun v3() {
        val card = manifest(3, """{"anim":{"type":"pmx"},"lines":"vits/lines.json","persona":"persona.txt"}""")
        assertNull(card.live2dPath)
        assertEquals("vits/lines.json", card.linesPath)
        assertEquals("persona.txt", card.personaPath)
    }
    @Test fun badCards() {
        listOf("""{"anim":{"type":"live2d"}}""", """{"live2d":{}}""", """{"persona":"../x"}""",
            """{"avatar":{"type":"Live2D"}}""").forEach { assertTrue(runCatching { manifest(3,it) }.isFailure) }
        assertTrue(runCatching { manifest(4,"{}") }.isFailure)
    }
    @Test fun failedSwapKeepsOld() {
        val target = tmp.newFolder("card")
        File(target,"old").writeText("old")
        assertTrue(runCatching { LocalImports.replaceDirectory(File(tmp.root, "missing"),target) }.isFailure)
        assertEquals("old", File(target,"old").readText())
    }
    @Test fun reimportRetainsBinding() {
        val target = tmp.newFolder("card")
        val bound = File(target,".bound").apply { mkdir() }
        File(bound,"entry.txt").writeText("m")
        LocalImports.replaceDirectory(tmp.newFolder("new"),target)
        assertEquals("m",File(bound,"entry.txt").readText())
    }
    @Test fun duplicateModels() {
        val bytes = ByteArray(1024*1024)
        "GGUF".toByteArray().copyInto(bytes)
        val a = LocalImports.model(tmp.root,"demo.gguf",bytes.inputStream()) {}
        bytes[100] = 1
        val b = LocalImports.model(tmp.root,"demo.gguf",bytes.inputStream()) {}
        assertNotEquals(a,b)
        assertEquals(0,a.readBytes()[100].toInt())
        assertArrayEquals(bytes,b.readBytes())
    }
    @Test fun invalidModelsLeaveNothing() {
        listOf("GGUF","wrong").forEach {
            assertTrue(runCatching { LocalImports.model(tmp.root,"model",it.byteInputStream()) {} }.isFailure)
        }
        assertTrue(tmp.root.list()!!.isEmpty())
    }
    @Test fun live2d() {
        fun archive(texture: Boolean): InputStream {
            val buffer = ByteArrayOutputStream()
            ZipOutputStream(buffer).use { zip ->
                fun add(name:String, value:String) {
                    zip.putNextEntry(ZipEntry("folder/$name"))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
                add("m.model3.json", """{"FileReferences":{"Moc":"m.moc3","Textures":["a.png"]}}""")
                add("m.moc3","data")
                if (texture) add("a.png","texture")
            }
            return buffer.toByteArray().inputStream()
        }
        LocalImports.bind(tmp.root,archive(true))
        assertTrue(runCatching { LocalImports.bind(tmp.root,archive(false)) }.isFailure)
        assertEquals("folder/m.model3.json", File(tmp.root,".bound/entry.txt").readText())
        assertTrue(File(tmp.root,".bound/folder/a.png").exists())
    }
    @Test fun history() {
        val a = Dialogue.forCard("a")
        repeat(65) { a.record("question $it","jp", "answer $it") }
        assertEquals(50, a.turns.value.size)
        assertFalse(a.prompt("next").contains("answer 62"))
        assertTrue(a.prompt("next").contains("answer 63"))
        assertEquals("next", Dialogue.forCard("b").prompt("next"))
        Dialogue.remove("a")
        assertTrue(Dialogue.forCard("a").turns.value.isEmpty())
    }
}
