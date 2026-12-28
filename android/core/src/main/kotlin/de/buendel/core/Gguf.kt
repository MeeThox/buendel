package de.buendel.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/** Wie schwer die Teile eines Modells sind. */
class ModelLayout(
    /** Eingabetabelle, bleibt immer beim Chef. */
    val input: Long,
    /** Eine Zahl pro Schicht. */
    val blocks: LongArray,
    /** Ausgabeschicht, liegt hinter der letzten Schicht. */
    val output: Long,
    /** Gesprächsspeicher pro Schicht. */
    val cachePerBlock: Long = 0,
) {
    /** Die Schichten brauchen verschieden viel, deshalb ein Viertel Reserve. */
    fun with(cache: Long) = ModelLayout(input, blocks, output, cache / blocks.size * 5 / 4)
}

/** Liest den Kopf einer GGUF-Datei, ohne die Gewichte zu laden. */
object Gguf {
    private val BLOCK = Regex("""^blk\.(\d+)\.""")

    fun layout(file: File): ModelLayout = FileInputStream(file).use { raw ->
        val input = Reader(BufferedInputStream(raw, 1 shl 18))
        if (input.u32() != 0x46554747L) throw IOException("Das ist keine Modelldatei.")
        input.u32()
        val tensorCount = input.u64().toInt()
        val metaCount = input.u64().toInt()
        val meta = HashMap<String, Long>()
        repeat(metaCount) {
            val key = input.string()
            input.value(input.u32().toInt())?.let { meta[key] = it }
        }
        val names = Array(tensorCount) { "" }
        val offsets = LongArray(tensorCount)
        for (i in 0 until tensorCount) {
            names[i] = input.string()
            repeat(input.u32().toInt()) { input.u64() }
            input.u32()
            offsets[i] = input.u64()
        }
        val alignment = meta["general.alignment"] ?: 32L
        val dataStart = (input.position + alignment - 1) / alignment * alignment
        measure(names, offsets, file.length() - dataStart, meta)
    }

    private fun measure(names: Array<String>, offsets: LongArray, dataSize: Long, meta: Map<String, Long>): ModelLayout {
        val blocks = LongArray((meta.entries.firstOrNull { it.key.endsWith(".block_count") }?.value ?: 0).toInt())
        if (blocks.isEmpty()) throw IOException("Die Modelldatei nennt keine Schichten.")
        var embedding = 0L
        var otherInput = 0L
        var output = 0L
        val order = offsets.indices.sortedBy { offsets[it] }
        order.forEachIndexed { at, i ->
            val size = (if (at + 1 < order.size) offsets[order[at + 1]] else dataSize) - offsets[i]
            val block = BLOCK.find(names[i])?.groupValues?.get(1)?.toInt()
            when {
                block != null && block < blocks.size -> blocks[block] += size
                names[i] == "token_embd.weight" -> embedding = size
                names[i].startsWith("output") -> output += size
                else -> otherInput += size
            }
        }
        // Ohne eigene Ausgabetabelle benutzt das Modell die Eingabetabelle ein zweites Mal.
        if ("output.weight" !in names) output += embedding
        return ModelLayout(embedding + otherInput, blocks, output)
    }

    private class Reader(input: InputStream) {
        private val data = DataInputStream(input)
        var position = 0L
            private set

        private fun u8(): Long = data.readUnsignedByte().toLong().also { position++ }
        private fun u16(): Long = u8() or (u8() shl 8)
        fun u32(): Long = u16() or (u16() shl 16)
        fun u64(): Long = u32() or (u32() shl 32)

        fun string(): String {
            val size = u64()
            if (size !in 0..(16L shl 20)) throw IOException("Die Modelldatei ist beschädigt.")
            val bytes = ByteArray(size.toInt())
            data.readFully(bytes)
            position += size
            return String(bytes, Charsets.UTF_8)
        }

        /** Gibt ganze Zahlen zurück, bei Listen die größte. Texte und Kommazahlen werden nur übersprungen. */
        fun value(type: Int): Long? = when (type) {
            0, 1, 7 -> u8()
            2, 3 -> u16()
            4, 5 -> u32()
            6 -> null.also { u32() }
            8 -> null.also { string() }
            9 -> {
                val inner = u32().toInt()
                var max: Long? = null
                for (i in 0 until u64()) value(inner)?.let { max = maxOf(max ?: it, it) }
                max
            }
            10, 11 -> u64()
            12 -> null.also { u64() }
            else -> throw IOException("Die Modelldatei ist beschädigt.")
        }
    }
}
