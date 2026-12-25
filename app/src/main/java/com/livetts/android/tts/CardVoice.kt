package com.livetts.android.tts

import com.mindspore.Model
import com.mindspore.MSTensor
import com.mindspore.config.*
import java.io.File

/** The owning TtsEngine serializes resize, prediction and disposal. */
internal class CardVoice(private val dir: File, private val meta: VitsMeta, private val onnx: OnnxTts) : AutoCloseable {
    private var encoder: Model? = null
    private var decoder: Model? = null

    private fun build(name: String): Model {
        val file = File(dir, name)
        require(file.canonicalPath.startsWith(dir.canonicalPath + File.separator))
        require(file.length() > 1024 * 1024)
        file.inputStream().use {
            val header = ByteArray(8)
            require(it.read(header) == 8 && String(header, 4, 4, Charsets.US_ASCII) == "MSL2")
        }
        val ctx = MSContext()
        try {
            check(ctx.init(2, 0) && ctx.addDeviceInfo(DeviceType.DT_CPU, false))
            val model = Model()
            try {
                check(model.build(file.absolutePath, ModelType.MT_MINDIR_LITE, ctx))
                check(model.inputs.size == 3)
                return model
            } catch (e: Throwable) { model.free(); throw e }
        } finally { ctx.free() }
    }

    fun open() {
        if (decoder != null) return
        try {
            val name = requireNotNull(meta.modelText2Dur)
            val graph = File(dir, name)
            require(graph.canonicalPath.startsWith(dir.canonicalPath + File.separator))
            // This exact HK416 export fails at the attention Where operator in Lite.
            // Use its paired ONNX encoder only; never substitute a different character's weights.
            if (graph.length() == 28114480L && meta.symbols.size == TtsConfig.SYMBOL_COUNT_HK416 &&
                onnx.sha256(graph) == "78C5D6033AC7E14C64951D7B40416F442E645F7F6616D6EE7405E00787804BC7") {
                onnx.open()
            } else encoder = build(name)
            decoder = build(requireNotNull(meta.modelMel2Wav))
        } catch (e: Throwable) { close(); throw e }
    }

    private fun MSTensor.ints(values: IntArray) {
        check(when (dataType) {
            DataType.kNumberTypeInt64 -> setData(LongArray(values.size) { values[it].toLong() })
            DataType.kNumberTypeInt32 -> setData(values)
            else -> false
        })
    }

    fun encode(ids: IntArray, sid: Int): OnnxTts.Encoded {
        open()
        val m = encoder ?: return onnx.text2Dur(ids, sid)
        val n = ids.size
        check(m.resize(m.inputs, arrayOf(intArrayOf(1,n), intArrayOf(1), intArrayOf(1))))
        val inputs = m.inputs
        inputs[0].ints(ids)
        inputs[1].ints(intArrayOf(n))
        inputs[2].ints(intArrayOf(sid))
        check(m.predict())
        val out = m.outputs
        try {
            fun read(key: String, index: Int, count: Int) =
                (out.find { it.tensorName() == key } ?: out[index]).floatData.also { check(it.size == count) }
            val size = n * TtsConfig.HIDDEN_DIM
            return OnnxTts.Encoded(n, read("m_p",0,size), read("logs_p",1,size),
                read("x_mask",2,n), read("logw",3,n))
        } finally { out.forEach { it.free() } }
    }

    fun decode(z: FloatArray, frames: Int, sid: Int): FloatArray {
        val m = checkNotNull(decoder)
        check(m.resize(m.inputs, arrayOf(intArrayOf(1,TtsConfig.HIDDEN_DIM,frames),
            intArrayOf(1,1,frames), intArrayOf(1))))
        val inputs = m.inputs
        check(inputs[0].setData(z) && inputs[1].setData(FloatArray(frames) { 1f }))
        inputs[2].ints(intArrayOf(sid))
        check(m.predict())
        val out = m.outputs
        try { return out.first().floatData } finally { out.forEach { it.free() } }
    }

    override fun close() {
        decoder?.free()
        decoder = null
        encoder?.free()
        encoder = null
    }
}
