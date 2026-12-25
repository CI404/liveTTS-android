package com.livetts.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 卡内 MindSpore 语音目录解析（纯逻辑）：安全相对路径 + meta.json 存在才生效。 */
class CardVoiceDirTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun voiceDir(cardDir: File, rel: String = "vits", meta: Boolean = true): File {
        val dir = File(cardDir, rel).apply { mkdirs() }
        if (meta) File(dir, "meta.json").writeText("{}")
        return dir
    }

    private fun card(
        dir: File,
        voice: String? = """{"dir":"vits"}""",
        voiceDir: String? = "vits",
    ) = CardStore.Card(
        id = "c1",
        name = "C1",
        subtitle = "",
        dir = dir,
        linesFile = null,
        personaFile = null,
        voice = voice,
        voiceDir = voiceDir,
    )

    @Test fun explicitVoiceDirectoryWithMetaJson() {
        val cardDir = tmp.newFolder("card")
        val dir = voiceDir(cardDir)
        assertEquals(dir.canonicalFile, CardStore.resolveCardVoiceDir(cardDir, "vits", hasVoice = true))
        assertEquals(dir.canonicalFile, card(cardDir).cardVoiceDir)
    }

    @Test fun declaredVoiceDefaultsToVitsDirectory() {
        val cardDir = tmp.newFolder("card")
        val dir = voiceDir(cardDir)
        // contents.voice 存在但没写 dir：按 vits 处理（GPT 卡格式与 TtsEngine accent 读取的默认）。
        assertEquals(dir.canonicalFile, CardStore.resolveCardVoiceDir(cardDir, null, hasVoice = true))
        assertEquals(dir.canonicalFile, card(cardDir, voice = """{"dir":"vits"}""", voiceDir = null).cardVoiceDir)
    }

    @Test fun nestedVoiceDirectoryAndBlankDir() {
        val cardDir = tmp.newFolder("card")
        val nested = voiceDir(cardDir, "voice/hk416")
        assertEquals(nested.canonicalFile, CardStore.resolveCardVoiceDir(cardDir, "voice/hk416", hasVoice = true))
        // 空白 dir 等同于未写：回退默认的 vits 目录；没有 vits/meta.json 时不生效。
        assertNull(CardStore.resolveCardVoiceDir(cardDir, "  ", hasVoice = true))
        val defaultDir = voiceDir(cardDir)
        assertEquals(defaultDir.canonicalFile, CardStore.resolveCardVoiceDir(cardDir, "  ", hasVoice = true))
    }

    @Test fun noVoiceDeclarationOrMissingMetaJsonDisablesCardVoice() {
        val cardDir = tmp.newFolder("card")
        voiceDir(cardDir)
        assertNull(CardStore.resolveCardVoiceDir(cardDir, null, hasVoice = false))
        assertNull(card(cardDir, voice = null, voiceDir = null).cardVoiceDir)
        // voiceDir 写了但 voice 声明不存在：没声明语音就不算卡内语音。
        assertNull(card(cardDir, voice = null, voiceDir = "vits").cardVoiceDir)
        val other = tmp.newFolder("card2")
        voiceDir(other, meta = false)
        assertNull(CardStore.resolveCardVoiceDir(other, "vits", hasVoice = true))
        val missing = tmp.newFolder("card3")
        assertNull(CardStore.resolveCardVoiceDir(missing, "vits", hasVoice = true))
    }

    @Test fun unsafeRelativePathsAreRejected() {
        val cardDir = tmp.newFolder("card")
        voiceDir(cardDir)
        // 卡外也放一个带 meta.json 的目录，确认不会被接受。
        val outside = tmp.newFolder("outside").apply { File(this, "meta.json").writeText("{}") }
        for (bad in listOf(
            "../outside", "..", "vits/../../outside", "/etc", "\\vits", "C:\\vits", "vits\\sub", "a/../../outside",
        )) {
            assertNull("should reject '$bad'", CardStore.resolveCardVoiceDir(cardDir, bad, hasVoice = true))
        }
        // 确认外部目录本身是"合法声音目录"，被拒只是因为路径逃出了卡目录。
        assertEquals(outside.canonicalFile, CardStore.resolveCardVoiceDir(outside, ".", hasVoice = true))
    }
}
