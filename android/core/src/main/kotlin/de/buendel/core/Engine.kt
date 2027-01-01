package de.buendel.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit

/** Alle Handys brauchen dieselbe Fassung, sonst verstehen sich die Rechendienste nicht. */
const val ENGINE_VERSION = "llama.cpp b13368"

internal val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

/** Ein laufender Teil von llama.cpp als eigener Prozess. Stürzt er ab, lebt die App weiter. */
class EngineProcess private constructor(
    platform: Platform,
    binary: File,
    args: List<String>,
    val port: Int,
    onLine: (String) -> Unit,
) {
    private val tail = ArrayDeque<String>()
    private val process: Process
    private val reader: Thread

    init {
        val work = File(platform.dataDir, "engine").apply { mkdirs() }
        val builder = ProcessBuilder(listOf(binary.path) + args).directory(binary.parentFile).redirectErrorStream(true)
        builder.environment().apply {
            put("LD_LIBRARY_PATH", platform.libDir.path)
            put("HOME", work.path)
            put("TMPDIR", work.path)
            put("LLAMA_CACHE", work.path)
            // Die Handys reden nur über den Chef miteinander, nie direkt.
            put("GGML_RPC_NO_COMM", "1")
        }
        process = synchronized(running) {
            if (!open) throw IOException("Bündel wird gerade beendet.")
            builder.start().also { running += this }
        }
        process.outputStream.close()
        reader = background("engine-log") {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(tail) {
                        tail.addLast(line)
                        if (tail.size > 60) tail.removeFirst()
                    }
                    onLine(line)
                }
            }
        }
    }

    val alive: Boolean get() = process.isAlive

    /** Wahr, wenn der Prozess innerhalb der Zeit endet. */
    fun ended(withinMs: Long): Boolean = process.waitFor(withinMs, TimeUnit.MILLISECONDS)

    /** Die letzten Zeilen, die nach einem Fehler aussehen. */
    fun trouble(): String {
        reader.join(500)
        val lines = synchronized(tail) { tail.toList() }
        return lines.filter { TROUBLE.containsMatchIn(it) }.ifEmpty { lines }.takeLast(3).joinToString("\n")
    }

    fun stop() {
        synchronized(running) { running -= this }
        process.destroy()
        if (!ended(2000)) {
            process.destroyForcibly()
            ended(3000)
        }
    }

    /** Wahr, sobald das Modell geladen ist und Fragen annimmt. */
    fun healthy(): Boolean = answers("/health")

    fun answers(path: String, key: String = ""): Boolean = try {
        val http = connect(path, key, 2000)
        (http.responseCode == 200).also { http.disconnect() }
    } catch (_: IOException) {
        false
    }

    /** Eine kurze Frage an die Engine. */
    fun json(method: String, path: String, key: String, body: String? = null): JsonObject {
        val http = connect(path, key, 30_000)
        try {
            http.requestMethod = method
            if (body != null) {
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                http.outputStream.use { it.write(body.toByteArray()) }
            }
            if (http.responseCode >= 400) throw IOException("Fehler ${http.responseCode}: ${http.errorStream?.bufferedReader()?.readText()?.take(300)}")
            return json.parseToJsonElement(http.inputStream.bufferedReader().use { it.readText() }).jsonObject
        } finally {
            http.disconnect()
        }
    }

    /** Lässt das Modell kurz schreiben und sagt, wie viele Token es pro Sekunde schafft. */
    fun speed(key: String): Double? = runCatching {
        val body = """{"prompt":"Es war einmal ein Bauer, der","n_predict":24,"temperature":0,"cache_prompt":false,"ignore_eos":true}"""
        json("POST", "/completion", key, body)["timings"]!!.jsonObject["predicted_per_second"]!!.jsonPrimitive.double
    }.getOrNull()

    private fun connect(path: String, key: String, readMs: Int) = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
        connectTimeout = 1000
        readTimeout = readMs
        if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
    }

    private fun awaitPort() {
        repeat(200) {
            if (!alive) throw IOException("Der Rechendienst startet nicht: ${trouble()}")
            try {
                Socket(loopback, port).close()
                return
            } catch (_: IOException) {
                Thread.sleep(100)
            }
        }
        stop()
        throw IOException("Der Rechendienst antwortet nicht.")
    }

    companion object {
        /** So viele MB lässt llama.cpp auf der Grafikkarte frei. */
        private const val CARD_SPARE = 768

        private val TROUBLE = Regex("error|fail|abort|unable|cannot", RegexOption.IGNORE_CASE)

        private val running = HashSet<EngineProcess>()
        private var open = true

        fun open() = synchronized(running) { open = true }

        /**
         * Beendet alles und lässt nichts Neues mehr zu. Sonst könnte ein anderes Gerät genau beim Beenden noch einen
         * Auftrag schicken, und die Engine rechnete weiter, obwohl die App schon zu ist.
         */
        fun close() = synchronized(running) {
            open = false
            running.toList()
        }.forEach { it.stop() }

        private fun freePort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

        /**
         * Rechendienst: nimmt Schichten vom Chef an und rechnet sie, auf dem Prozessor, der Grafikkarte oder beiden.
         * Der Chef sieht dann zwei Geräte, zuerst den Prozessor. Hört nur auf dem Gerät selbst.
         */
        fun worker(platform: Platform, cache: Boolean, card: Card?, processor: Boolean): EngineProcess {
            val port = freePort()
            val devices = listOfNotNull("CPU".takeIf { processor }, card?.device).joinToString(",")
            val args = listOf("-H", "127.0.0.1", "-p", "$port", "-t", "${platform.threads}", "-d", devices) + if (cache) listOf("-c") else emptyList()
            return EngineProcess(platform, platform.rpcBinary, args, port) {}.also { it.awaitPort() }
        }

        /**
         * Fragen und Antworten. [remotes] sind die Schichten bei den Helfern. Von den Schichten, die hier bleiben,
         * kommen die letzten [onCard] auf die Grafikkarte. Ohne Helfer verteilt llama.cpp selbst, das kann es genauer.
         */
        fun server(
            platform: Platform, model: File, name: String, apiKey: String, context: Int = Planner.CONTEXT, card: Card? = null,
            onCard: Int = 0, remotes: List<Remote> = emptyList(), onLine: (String) -> Unit = {},
        ): EngineProcess {
            val port = freePort()
            val args = mutableListOf(
                "-m", model.path, "-a", name, "--host", "127.0.0.1", "--port", "$port", "--api-key", apiKey,
                "-c", "$context", "-np", "1", "-t", "${platform.threads}",
                "-cram", "${platform.talkCache}", "--no-ui", "--offline", "-lv", "4",
                // Nachdenken schaltet jede Anfrage bei Bedarf selbst ein.
                "--reasoning", "off", "--reasoning-effort", "low", "--sse-ping-interval", "5",
            )
            if (card != null && remotes.isEmpty()) {
                args += listOf("-dev", card.device, "-fit", "on", "-fitt", "$CARD_SPARE")
            } else {
                val places = listOfNotNull(card?.takeIf { onCard > 0 }?.let { it.device to onCard }) + remotes.mapIndexed { i, it -> "RPC$i" to it.units }
                if (remotes.isNotEmpty()) args += listOf("--rpc", remotes.map { "127.0.0.1:${it.port}" }.distinct().joinToString(","))
                args += listOf("-fit", "off", "-ngl", "${places.sumOf { it.second }}", "-dev", places.joinToString(",") { it.first }.ifEmpty { "none" })
                if (places.isNotEmpty()) args += listOf("-ts", places.joinToString(",") { "${it.second}" })
            }
            return EngineProcess(platform, platform.serverBinary, args, port, onLine)
        }

        /** Das Bildprogramm. Die Gewichte liegen im Arbeitsspeicher und kommen nur zum Rechnen auf die Grafikkarte. */
        fun studio(platform: Platform, model: PictureSpec, file: (ModelSpec) -> File, apiKey: String, card: Card?): EngineProcess {
            val port = freePort()
            val args = listOf(
                "--llm", file(model.text).path, "--diffusion-model", file(model.paint).path, "--vae", file(model.pixels).path,
                "--listen-ip", "127.0.0.1", "--listen-port", "$port", "--api-key", apiKey, "--no-media-view",
                "--output-dir", File(platform.dataDir, "engine").path, "-t", "${platform.threads}",
                "--backend", card?.device?.lowercase() ?: "cpu",
            ) + (
                // Ohne Karte bleiben die Gewichte in ihren Dateien. Das spart mehrere GB Arbeitsspeicher und kostet keine Zeit.
                if (card == null) listOf("--mmap")
                // Auf der Karte bleibt 1 GB frei. Füllt das Bild sie ganz, lagert Windows aus und es dauert dreimal so lange.
                else listOf("--offload-to-cpu", "--max-vram", "-1")
            ) + model.parts.map { file(it).parent }.distinct().flatMap { listOf("--model-dir", it) }
            return EngineProcess(platform, platform.paintBinary!!, args, port) {}
        }
    }
}

/** So viele Schichten rechnet ein Helfer hinter [port], auf seiner Grafikkarte oder dem Prozessor. */
data class Remote(val port: Int, val units: Int, val card: Boolean = false)

internal fun background(name: String, block: () -> Unit): Thread = Thread(block, name).apply {
    isDaemon = true
    start()
}
