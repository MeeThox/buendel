package de.buendel.core

import java.io.File
import java.util.concurrent.TimeUnit

/** Eine Grafikkarte mit eigenem Speicher. Sie rechnet mehrmals so schnell wie der Prozessor. */
class Card(val device: String, val name: String, val free: Long) {
    /** So viel darf ein Modell belegen. Der Rest bleibt für den Bildschirm und für Rechenpuffer. */
    val room: Long get() = (free - RESERVE).takeIf { it >= WORTH } ?: 0

    companion object {
        private const val MB = 1024L * 1024
        private const val RESERVE = 1200 * MB

        /** Darunter lohnt sich der Umweg über die Karte nicht. */
        private const val WORTH = 1000 * MB

        private val OWN_MEMORY = Regex("""ggml_vulkan: (\d+) = .*\| uma: 0 \|""")
        private val DEVICE = Regex("""^\s*Vulkan(\d+): (.+) \(\d+ MiB, (\d+) MiB free\)""")

        /** Fragt llama.cpp nach den Karten und nimmt die mit dem meisten freien Speicher. */
        fun find(server: File): Card? = runCatching {
            val process = ProcessBuilder(server.path, "-lv", "5", "--list-devices").directory(server.parentFile).redirectErrorStream(true).start()
            // Hängt der Treiber, geht es ohne Karte weiter.
            background("karte") { if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly() }
            parse(process.inputStream.bufferedReader().readLines())
        }.getOrNull()

        /** Karten ohne eigenen Speicher zählen nicht: Sie nähmen dem Prozessor nur seinen weg. */
        internal fun parse(lines: List<String>): Card? {
            val own = lines.mapNotNull { OWN_MEMORY.find(it)?.groupValues?.get(1) }.toSet()
            return lines.mapNotNull { DEVICE.find(it)?.groupValues }
                .filter { it[1] in own }
                .map { Card("Vulkan${it[1]}", it[2], it[3].toLong() * MB) }
                .maxByOrNull { it.free }
        }
    }
}
