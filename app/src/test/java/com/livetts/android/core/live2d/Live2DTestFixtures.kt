package com.livetts.android.core.live2d

import com.livetts.android.core.CardStore
import com.livetts.android.core.live2d.Live2DLibrary.Live2DModelInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** 外置 Live2D 库/绑定单测共用的小工具（只在 test source set）。 */
internal object Live2DTestFixtures {

    fun tempDir(prefix: String): File =
        Files.createTempDirectory("livetts-$prefix-").toFile().canonicalFile

    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    fun writeBytes(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    fun model3Json(
        name: String? = null,
        moc: String? = "model.moc3",
        textures: List<String> = listOf("textures/tex0.png"),
        motionGroups: List<String> = listOf("Idle"),
        parameters: List<String>? = null,
    ): String {
        val root = JSONObject()
        if (name != null) root.put("Name", name)
        val refs = JSONObject()
        if (moc != null) refs.put("Moc", moc)
        refs.put("Textures", JSONArray().also { a -> textures.forEach { a.put(it) } })
        val motions = JSONObject()
        for (g in motionGroups) motions.put(g, JSONArray())
        refs.put("Motions", motions)
        if (parameters != null) {
            refs.put("Parameters", JSONArray().also { a ->
                parameters.forEach { if (it.startsWith("{")) a.put(JSONObject(it)) else a.put(it) }
            })
        }
        root.put("FileReferences", refs)
        return root.toString()
    }

    /** 建一个模型目录：entry 默认 `model.model3.json`；mocBytes 默认 MOC3 + 版本 4。 */
    fun createModel(
        root: File,
        id: String,
        model3: String? = model3Json(name = id),
        entry: String = "model.model3.json",
        mocBytes: ByteArray? = byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 4),
        extra: Map<String, String> = emptyMap(),
    ): File {
        val dir = File(root, id)
        dir.mkdirs()
        if (model3 != null) write(File(dir, entry), model3)
        if (mocBytes != null) writeBytes(File(dir, "model.moc3"), mocBytes)
        for ((name, text) in extra) write(File(dir, name), text)
        return dir
    }

    fun card(
        id: String = "hk416",
        name: String = "HK416",
        live2dEntry: String? = null,
        live2dHint: String? = null,
    ): CardStore.Card = CardStore.Card(
        id = id,
        name = name,
        subtitle = "",
        dir = File("/unused/$id"),
        linesFile = null,
        personaFile = null,
        live2dEntry = live2dEntry,
        live2dHint = live2dHint,
    )

    fun model(
        id: String,
        name: String = id,
        entry: String = "$id.model3.json",
        motionGroups: List<String> = emptyList(),
        textures: Int = 0,
        paramSig: String? = null,
        forCard: String? = null,
        mocVersion: Int = 0,
        params: List<String> = emptyList(),
    ): Live2DModelInfo = Live2DModelInfo(
        modelId = id,
        name = name,
        entry = entry,
        motionGroups = motionGroups,
        textures = textures,
        mocVersion = mocVersion,
        paramSig = paramSig,
        params = params,
        forCard = forCard,
        dir = "live2d/$id",
    )

    fun binding(
        modelId: String,
        source: String = AvatarBinding.SOURCE_AUTO,
        confirmed: Boolean = false,
        boundAt: String = "",
        basis: List<String> = emptyList(),
        confidence: String? = null,
    ): AvatarBinding = AvatarBinding(
        modelId = modelId,
        source = source,
        confirmed = confirmed,
        boundAt = boundAt,
        basis = basis,
        confidence = confidence,
    )
}
