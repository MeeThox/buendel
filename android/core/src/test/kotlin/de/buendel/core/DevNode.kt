package de.buendel.core

import java.io.File
import java.io.InputStream

/**
 * Ein „Handy" als PC-Prozess, zum Testen ohne Gerät. Mehrere davon bilden ein echtes Bündel.
 *
 * Mit der Umgebungsvariablen BUENDEL_KARTE=1 ist es ein PC, dessen Grafikkarte mitrechnet.
 *
 * Mit BUENDEL_UPDATE="Adresse Schlüssel Nummer" sucht es dort nach Updates und hält sich für die Fassung mit dieser Nummer.
 *
 * BUENDEL_BILDER ist der Ordner mit stable-diffusion.cpp. Damit rechnet ein PC auch Bilder. Mit BUENDEL_HANDYBILDER tut es ein Handy.
 *
 * BUENDEL_AUSSEN ist ein Ordner für Modelle, der eine Neuinstallation übersteht.
 *
 * Aufruf: DevNode <Name> <Port> <Datenordner> <Ordner mit llama.cpp für Windows> <RAM in GB> [Ordner der Oberfläche]
 */
fun main(args: Array<String>) {
    val platform = DevPlatform(args[0], File(args[2]), File(args[3]), args[4].toDouble(), args.getOrNull(5)?.let(::File))
    val node = Node(platform, args[1].toInt())
    node.start()
    println("BEREIT http://127.0.0.1:${args[1]}/#t=${node.localToken}")
    Runtime.getRuntime().addShutdownHook(Thread { node.stop() })
    // Endet mit dem Elternprozess, damit keine Engine übrig bleibt.
    while (System.`in`.read() >= 0) Unit
    node.stop()
}

class DevPlatform(
    override val defaultName: String,
    override val dataDir: File,
    override val libDir: File,
    private val ramGb: Double,
    private val web: File? = null,
    private val paint: File? = null,
) : Platform {
    override val chip = "Simuliert"
    private val pc = System.getenv("BUENDEL_KARTE") == "1"
    override val kind = if (pc) "pc" else "phone"
    override val threads = if (pc) 10 else 4
    override val serverBinary = File(libDir, "llama-server.exe")
    override val rpcBinary = File(libDir, "ggml-rpc-server.exe")
    override val paintBinary = paint ?: System.getenv(if (pc) "BUENDEL_BILDER" else "BUENDEL_HANDYBILDER")?.let { File(it, "sd-server.exe") }
    override fun card() = if (pc) Card.find(serverBinary) else null
    override val updates = System.getenv("BUENDEL_UPDATE")?.split(' ')?.let { (from, secret, number) ->
        object : Updates {
            override val code = number.toLong()
            override val version = "Test $number"
            override val url = from
            override val key = secret
            override fun install(file: File) = log("INSTALLIERT ${file.path}")
        }
    }
    override fun sharedModels() = System.getenv("BUENDEL_AUSSEN")?.let(::File)
    override fun ramTotal() = (ramGb * 1e9).toLong()
    override fun ramFree() = ramTotal() / 2
    override fun power() = if (pc) Power(-1, true, 0) else Power(80, false, 0)
    override fun asset(path: String): InputStream? = web?.resolve(path)?.takeIf { it.isFile }?.inputStream()
    override fun busy(active: Boolean) = log(if (active) "wach" else "Ruhe")
    override fun log(message: String) = println("[$defaultName] $message")
}
