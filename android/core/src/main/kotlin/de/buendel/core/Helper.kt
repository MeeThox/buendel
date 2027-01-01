package de.buendel.core

import java.io.File
import java.io.IOException
import java.net.Socket

/** Die Arbeit, die dieses Gerät für einen Chef übernimmt. */
internal class Helper(private val node: Node) {
    @Volatile var job: JobInfo? = null
        private set

    @Volatile private var engine: EngineProcess? = null
    @Volatile private var apiKey = ""
    private var chiefSeen = 0L

    private val cacheDir = File(node.platform.dataDir, "engine/rpc")

    /** Der Rechendienst merkt sich empfangene Schichten. Der nächste Start geht dadurch viel schneller. */
    fun cacheBytes(): Long = cacheDir.listFiles()?.sumOf { it.length() } ?: 0

    fun clearCache() {
        if (job?.mode == Mode.SPLIT) throw HttpError(409, "Das Gerät rechnet gerade mit. Beende erst das Bündel.")
        cacheDir.deleteRecursively()
    }

    /** Nimmt gleich Schichten entgegen. Kehrt zurück, wenn der Rechendienst bereit ist. */
    @Synchronized
    fun work(order: WorkerRequest, chief: String) {
        begin(order.session, chief, Mode.SPLIT)
        val bytes = order.bytes
        try {
            val card = if (order.card) node.freshCard() ?: throw IOException("Die Grafikkarte ist gerade belegt.") else null
            if (node.store.freeDisk() < bytes + SPARE_DISK) cacheDir.deleteRecursively()
            engine = EngineProcess.worker(node.platform, node.store.freeDisk() > bytes + SPARE_DISK, card, order.processor)
            job = job?.copy(phase = Phase.READY)
        } catch (e: IOException) {
            stop()
            throw HttpError(500, e.message ?: "Der Rechendienst startet nicht.")
        }
    }

    /** Lädt sein eigenes Modell und erledigt damit Aufgaben für den Leiter. Läuft im Hintergrund weiter. */
    @Synchronized
    fun think(session: String, chief: String, spec: ModelSpec) {
        begin(session, chief, Mode.TEAM, spec.id)
        val order = job
        val mine = { job?.let { it.session == session && it.model == order?.model } == true }
        background("solo") {
            try {
                node.store.start(spec) { node.sources(spec) }
                node.store.await(spec, { !mine() }) {
                    step(session, if (it.phase == "checking") "Datei wird geprüft" else "Lädt das Modell, ${it.done * 100 / it.total} %")
                }
                step(session, "Modell kommt in den Arbeitsspeicher")
                val key = randomToken()
                var card = node.freshCard()
                while (true) {
                    val server = synchronized(this) {
                        if (!mine()) return@background
                        apiKey = key
                        EngineProcess.server(node.platform, node.store.file(spec), spec.id, key, card = card).also { engine = it }
                    }
                    while (mine() && server.alive && !server.healthy()) Thread.sleep(300)
                    if (mine() && server.alive) {
                        step(session, "Wird kurz getestet")
                        server.speed(key)?.let { node.measured(spec.id, it) }
                        if (mine()) finish(session, Phase.READY, null)
                    }
                    while (mine() && !server.ended(1000)) Unit
                    if (!mine()) return@background
                    if (card == null) throw IOException("Das Modell ist abgestürzt. ${server.trouble()}")
                    node.log("Mit Grafikkarte abgestürzt: ${server.trouble()}")
                    card = null
                    finish(session, Phase.STARTING, null)
                }
            } catch (_: InterruptedException) {
                // Der Auftrag wurde zurückgezogen.
            } catch (e: Exception) {
                finish(session, Phase.FAILED, e.message ?: "Unbekannter Fehler")
            }
        }
    }

    private fun begin(session: String, chief: String, mode: Mode, model: String? = null) {
        if (node.studio.busy) throw HttpError(409, "${node.name} rechnet gerade ein Bild.")
        stop()
        chiefSeen = System.nanoTime()
        job = JobInfo(session, chief, mode, Phase.STARTING, "Wird vorbereitet", model = model)
    }

    @Synchronized
    private fun step(session: String, text: String) {
        job = job?.let { if (it.session == session) it.copy(step = text) else it }
    }

    @Synchronized
    private fun finish(session: String, phase: Phase, error: String?) {
        job = job?.let { if (it.session == session) it.copy(phase = phase, step = "", error = error) else it }
    }

    @Synchronized
    fun stop(session: String? = null) {
        if (session != null && job?.session != session) return
        job = null
        engine?.stop()
        engine = null
    }

    /** Räumt auf, wenn der Chef weg ist oder etwas anderes macht. Sonst bliebe der Speicher belegt. */
    fun tidy() {
        val current = job ?: return
        val chief = node.peers().firstOrNull { it.id == current.chief }
        if (chief?.online == true && chief.info?.session?.id == current.session) chiefSeen = System.nanoTime()
        if (System.nanoTime() - chiefSeen > 45_000_000_000) {
            node.log("Der Chef meldet sich nicht mehr. Dieses Gerät hört auf.")
            stop(current.session)
        }
    }

    /** Verbindet den Chef mit dem Rechendienst. */
    fun attach(channel: SecureChannel) {
        val port = engine?.takeIf { job?.mode == Mode.SPLIT && it.alive }?.port
        if (port == null) {
            channel.close()
            return
        }
        channel.readTimeout(0)
        bridge(Socket(loopback, port), channel)
    }

    fun endpoint(): Endpoint? =
        engine?.takeIf { job?.mode == Mode.TEAM && job?.phase == Phase.READY && it.alive }?.let { Endpoint(it.port, apiKey) }

    private companion object {
        const val SPARE_DISK = 2_000_000_000L
    }
}

/** Zugang zu einer laufenden Engine auf diesem Gerät. */
internal data class Endpoint(val port: Int, val apiKey: String)
