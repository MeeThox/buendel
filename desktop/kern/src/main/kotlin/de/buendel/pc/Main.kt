package de.buendel.pc

import com.sun.management.OperatingSystemMXBean
import de.buendel.core.Card
import de.buendel.core.Node
import de.buendel.core.Platform
import de.buendel.core.Power
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.management.ManagementFactory
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Bündel auf einem Windows-PC, gestartet von Buendel.exe. Beide reden zeilenweise miteinander:
 * Zeilen mit @ sind für das Fenster bestimmt, alles andere ist Protokoll. Schließt das Fenster die Eingabe, ist Schluss.
 */
fun main() {
    val platform = WindowsPlatform(File("").absoluteFile, File(System.getenv("BUENDEL_DATEN")))
    val node = try {
        start(platform)
    } catch (e: IOException) {
        tell("FEHLER", e.message ?: "Unbekannter Fehler")
        exitProcess(1)
    }
    thread(isDaemon = true, name = "status") {
        var shown = ""
        while (true) {
            val text = node.describe()
            if (text != shown) tell("STATUS", text)
            shown = text
            Thread.sleep(2000)
        }
    }
    generateSequence(::readLine).forEach(platform::hear)
    val busy = node.active
    node.stop()
    // Kurz warten, damit die anderen Geräte noch Bescheid bekommen.
    if (busy) Thread.sleep(700)
    exitProcess(0)
}

/** Den üblichen Anschluss benutzt manchmal schon ein anderes Programm. Dann geht es daneben weiter. */
private fun start(platform: Platform): Node {
    var problem: IOException? = null
    for (port in listOf(Node.PORT, 8767, 8768, 8769)) {
        try {
            return Node(platform, port).also {
                it.start()
                tell("BEREIT", "http://127.0.0.1:$port/#t=${it.localToken}")
            }
        } catch (e: IOException) {
            problem = e
        }
    }
    throw problem!!
}

private fun tell(what: String, text: String) = synchronized(System.out) { println("@$what $text") }

private class WindowsPlatform(private val home: File, override val dataDir: File) : Platform {
    private val system = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
    @Volatile private var power = Power(-1, true, 0)

    override val kind = "pc"

    /** Auf einem PC laufen nebenher mehr Programme als auf einem Handy. */
    override val defaultShare = 50
    override val talkCache = 1024
    override val defaultName: String = System.getenv("COMPUTERNAME") ?: "PC"
    override val chip: String = System.getenv("BUENDEL_CPU")?.trim()?.ifEmpty { null } ?: "PC"

    /** Zwei Kerne bleiben frei, damit der PC bedienbar bleibt. */
    override val threads = ((System.getenv("BUENDEL_KERNE")?.toIntOrNull() ?: (Runtime.getRuntime().availableProcessors() / 2)) - 2).coerceIn(2, 32)

    override val libDir = File(home, "engine")
    override val serverBinary = File(libDir, "llama-server.exe")
    override val rpcBinary = File(libDir, "ggml-rpc-server.exe")
    override val paintBinary = File(home, "bilder/sd-server.exe").takeIf { it.isFile }

    override fun card() = Card.find(serverBinary)
    override fun ramTotal() = system.totalMemorySize
    override fun ramFree() = system.freeMemorySize
    override fun power() = power

    override fun asset(path: String): InputStream? = File(home, "www/$path").takeIf { it.isFile }?.inputStream()
    override fun busy(active: Boolean) = tell("RECHNET", if (active) "1" else "0")
    override fun log(message: String) = println(message)

    /** Das Fenster meldet den Akkustand: „AKKU 80 1", ohne Akku „AKKU -1 1". */
    fun hear(line: String) {
        val words = line.split(' ')
        if (words[0] == "AKKU" && words.size == 3) power = Power(words[1].toIntOrNull() ?: -1, words[2] == "1", 0)
    }
}
