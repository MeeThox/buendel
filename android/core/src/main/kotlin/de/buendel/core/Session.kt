package de.buendel.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Ein Bündel in Betrieb. Lebt auf dem Gerät, auf dem gestartet wurde: dem Chef. */
internal class Session(private val node: Node, val spec: ModelSpec, val mode: Mode, private val even: Boolean) {
    val id = randomToken(8)
    val apiKey = randomToken()

    @Volatile var info = SessionInfo(id, node.id, mode, spec.id, even = even)
        private set

    @Volatile var engine: EngineProcess? = null
        private set

    @Volatile private var cancelled = false

    /** Wahr, nachdem ein Bild die Grafikkarte verlangt hat und bis das Modell wieder startet. */
    @Volatile private var paused = false

    /** Falsch, nachdem es mit Grafikkarte schiefging. Dann geht es ohne sie weiter. */
    private var cards = true
    private var cardUsed = false
    private val loaded = HashMap<String, Long>()

    /** Unter diesen Namen führt die Engine die Grafikkarten der Helfer. */
    @Volatile private var remoteCards = emptySet<String>()
    private val tunnels = CopyOnWriteArrayList<Tunnel>()

    private fun update(change: SessionInfo.() -> SessionInfo) = synchronized(this) { info = info.change() }

    fun start() {
        background("session") {
            try {
                node.store.start(spec) { node.sources(spec) }
                node.store.await(spec, { cancelled }) {
                    val step = if (it.phase == "checking") "Datei wird geprüft" else "${spec.name} wird geladen"
                    update { copy(step = step, progress = it.done.toDouble() / it.total) }
                }
                if (mode == Mode.TEAM) runTeam() else runSplit()
            } catch (e: Exception) {
                if (!cancelled) {
                    node.log("Bündel gescheitert: $e")
                    update { copy(phase = Phase.FAILED, step = "", progress = null, error = e.message ?: "Unbekannter Fehler") }
                }
            } finally {
                teardown()
                node.releaseHelpers(id)
            }
        }
    }

    fun stop() {
        cancelled = true
        teardown()
        node.releaseHelpers(id)
    }

    private fun teardown() {
        engine?.stop()
        engine = null
        tunnels.forEach { it.close() }
        tunnels.clear()
    }

    // ---- Geteilt: ein großes Modell, jedes Gerät rechnet einen Teil der Schichten ----

    private fun runSplit() {
        var failures = 0
        while (!cancelled) {
            rest()
            var trouble: String
            val began = System.nanoTime()
            try {
                val server = connect()
                trouble = watch(server)
            } catch (e: PlanException) {
                throw e
            } catch (e: IOException) {
                trouble = e.message ?: "Verbindung verloren"
            }
            val alone = info.members.size == 1
            teardown()
            if (cancelled) return
            if (paused) continue
            node.log("Bündel unterbrochen: $trouble")
            if (System.nanoTime() - began > 120_000_000_000) failures = 0
            if (++failures > 3) throw IOException("Das Bündel ist mehrmals ausgefallen. $trouble")
            // Fällt ein anderes Gerät aus, reißt es die Engine hier mit. Erst beim zweiten Mal liegt es wohl an der Karte.
            val blame = cardUsed && (alone || failures > 1)
            if (blame) cards = false
            val reason = if (blame) NO_CARD else "Ein Gerät ist ausgefallen. Das Bündel ordnet sich neu."
            update { copy(phase = Phase.STARTING, step = reason, progress = null) }
            Thread.sleep(3000)
            node.refreshPeers()
        }
    }

    private class PlanException(message: String) : IOException(message)

    private fun slot(info: NodeInfo) = if (cards) info.slot else info.slot.copy(card = 0)

    private fun connect(): EngineProcess {
        val card = if (cards) node.freshCard() else null
        val layout = Gguf.layout(node.store.file(spec))
        val self = node.info()
        val helpers = node.helpers(id).sortedByDescending { it.info!!.budget }
        val slots = listOf(slot(self)) + helpers.map { slot(it.info!!) }
        val plan = Planner.plan(spec, layout, slots, even) ?: throw PlanException(
            "Für ${spec.name} fehlen dem Bündel ${gigabytes(maxOf(Planner.missing(spec.bytes, slots), 100_000_000))} Arbeitsspeicher. " +
                "Nimm ein weiteres Gerät dazu oder ein kleineres Modell.",
        )
        val used = plan.shares.filter { it.units > 0 || it.id == self.id }
        val names = helpers.associate { it.id to it.name } + (self.id to self.name)
        val filled = layout.with(spec.cache(plan.context))
        val onCard = used.zip(used.map { share -> slots.first { it.id == share.id }.card }).associate { (share, room) -> share.id to Planner.onCard(filled, share, room) }
        cardUsed = onCard.values.any { it > 0 } || card != null && used.size == 1
        synchronized(loaded) { loaded.clear() }
        update {
            copy(
                layers = layout.blocks.size, context = plan.context, step = "Geräte werden vorbereitet", progress = null,
                spare = helpers.map { it.id } - used.map { it.id }.toSet(),
                members = used.map { Member(it.id, names.getValue(it.id), from = it.from, until = it.until, bytes = it.bytes) },
            )
        }
        val remotes = used.drop(1).flatMap { share ->
            val peer = helpers.first { it.id == share.id }
            val fast = onCard.getValue(share.id)
            val order = WorkerRequest(id, share.bytes, card = fast > 0, processor = fast < share.units)
            node.call(peer, "POST", "/peer/worker", json.encodeToString(WorkerRequest.serializer(), order), 40_000)
            val port = Tunnel(node, peer).also(tunnels::add).port
            listOf(Remote(port, share.units - fast), Remote(port, fast, card = true)).filter { it.units > 0 }
        }
        remoteCards = remotes.indices.filter { remotes[it].card }.map { "RPC$it" }.toSet()
        val server = EngineProcess.server(
            node.platform, node.store.file(spec), spec.id, apiKey, plan.context, card, onCard.getValue(self.id), remotes, ::readLog,
        )
        engine = server
        if (cancelled || paused) server.stop()
        val remoteBytes = used.drop(1).sumOf { it.bytes }
        while (!server.healthy()) {
            if (!server.alive) throw IOException(server.trouble())
            lostHelper()?.let { throw IOException("$it ist nicht mehr erreichbar.") }
            val sent = tunnels.sumOf { it.sent.get() }
            update {
                if (remoteBytes == 0L) copy(step = "Modell kommt in den Arbeitsspeicher")
                else copy(step = "Schichten werden verteilt", progress = (sent.toDouble() / remoteBytes).coerceAtMost(1.0))
            }
            Thread.sleep(400)
        }
        update {
            copy(phase = Phase.READY, step = "", progress = null, members = members.map { it.copy(phase = Phase.READY) })
        }
        return server
    }

    /** Die Engine meldet, wie viel wirklich auf welchem Gerät liegt. */
    private fun readLog(line: String) {
        val (device, port, size) = LOADED.find(line)?.destructured ?: return
        val bytes = (size.toDouble() * 1024 * 1024).toLong()
        // Ein PC, der mit Prozessor und Grafikkarte hilft, meldet beide einzeln.
        val parts = synchronized(loaded) {
            loaded[device] = bytes
            loaded.filterKeys { it.endsWith(":$port]") }
        }
        if (port.isEmpty()) return update { copy(members = members.map { if (it.id == node.id) it.copy(card = bytes) else it }) }
        val peer = tunnels.firstOrNull { it.port == port.toInt() }?.peerId ?: return
        val onCard = parts.filterKeys { it.substringBefore('[') in remoteCards }.values.sum()
        update { copy(members = members.map { if (it.id == peer) it.copy(loaded = parts.values.sum(), card = onCard) else it }) }
    }

    private fun lostHelper(): String? {
        val wanted = tunnels.map { it.peerId }
        return node.peers().firstOrNull { it.id in wanted && !it.online }?.name
    }

    private fun watch(server: EngineProcess): String {
        while (!server.ended(1000)) {
            if (cancelled) return ""
            lostHelper()?.let { return "$it ist nicht mehr erreichbar." }
        }
        return server.trouble()
    }

    // ---- Pause für ein Bild ----

    /** Gibt den Speicher frei, wenn gerade keine Antwort läuft. [rest] wartet dann, bis das Bild fertig ist. */
    @Synchronized
    fun pause(): Boolean {
        if (paused) return engine == null
        if (node.answering.get() > 0) return false
        paused = true
        update { copy(phase = Phase.STARTING, step = PAUSE, progress = null) }
        teardown()
        return true
    }

    /** Wartet, solange die Grafikkarte einem Bild gehört: hier oder, wenn das Modell verteilt ist, bei einem Helfer. */
    private fun rest() {
        if (paused) node.refreshPeers()
        while (!cancelled && (node.studio.busy || mode == Mode.SPLIT && node.peers().any { it.online && it.info?.studio?.busy == true })) {
            update { copy(phase = Phase.STARTING, step = PAUSE, progress = null) }
            Thread.sleep(500)
        }
        paused = false
    }

    // ---- Team: dieses Gerät leitet, die anderen erledigen Aufgaben, jedes mit seinem eigenen Modell ----

    private fun runTeam() {
        var failures = 0
        while (!cancelled) {
            rest()
            val card = if (cards) node.freshCard() else null
            val self = node.info()
            if (!Planner.fitsAlone(spec.bytes, slot(self))) {
                throw IOException("${spec.name} ist für dieses Gerät allein zu groß. Verteile es stattdessen auf mehrere.")
            }
            val context = Planner.context(spec, slot(self))
            update {
                copy(
                    phase = Phase.STARTING, step = if (cards) "Modell kommt in den Arbeitsspeicher" else NO_CARD, progress = null,
                    context = context, members = listOf(Member(self.id, self.name, model = spec.id)),
                )
            }
            val server = EngineProcess.server(node.platform, node.store.file(spec), spec.id, apiKey, context, card, onLine = ::readLog)
            engine = server
            if (cancelled || paused) server.stop()
            while (!cancelled && server.alive && !server.healthy()) Thread.sleep(300)
            if (server.alive) {
                update { copy(phase = Phase.READY, step = "", members = members.map { it.copy(phase = Phase.READY) }) }
            }
            while (!cancelled && !server.ended(2000)) invite()
            if (cancelled) return
            if (paused) continue
            val trouble = server.trouble()
            teardown()
            node.log("Das Modell ist abgestürzt: $trouble")
            if (card != null) cards = false
            if (++failures > 3) throw IOException("Das Modell stürzt immer wieder ab. $trouble")
            Thread.sleep(2000)
        }
    }

    /** Holt jedes Gerät ins Team, das ein passendes Modell hat. Wer später dazukommt oder ein anderes nimmt, macht ab dann damit mit. */
    private fun invite() {
        val team = node.helpers(id).mapNotNull { peer -> node.teamPick(peer.info!!)?.let { peer to it.id } }
        for ((peer, model) in team) {
            val job = peer.info!!.job?.takeIf { it.session == id }
            // Ältere Fassungen nennen ihr Modell nicht. Sie behalten, was sie haben.
            if (job != null && (job.model == null || job.model == model)) continue
            runCatching {
                node.call(peer, "POST", "/peer/solo", json.encodeToString(SoloRequest.serializer(), SoloRequest(id, model)))
            }.onFailure { node.log("${peer.name} macht nicht mit: ${it.message}") }
        }
        update {
            copy(
                members = members.take(1) + team.map { (peer, model) ->
                    val job = peer.info!!.job?.takeIf { it.session == id }
                    Member(peer.id, peer.name, job?.phase ?: Phase.STARTING, job?.error ?: job?.step ?: "Wird vorbereitet", model = job?.model ?: model)
                },
            )
        }
    }

    private companion object {
        val LOADED = Regex("""(Vulkan\d+|RPC\d*\[[^\]]*:(\d+)])\s+model buffer size\s*=\s*([\d.]+) MiB""")
        const val PAUSE = "Macht Pause, bis das Bild fertig ist"
        const val NO_CARD = "Die Grafikkarte macht Probleme. Es geht ohne sie weiter."
    }
}

@kotlinx.serialization.Serializable
internal data class WorkerRequest(val session: String, val bytes: Long, val card: Boolean = false, val processor: Boolean = true)

@kotlinx.serialization.Serializable
internal data class SoloRequest(val session: String, val modelId: String)

/** Lokaler Anschluss, der verschlüsselt beim Rechendienst eines anderen Geräts endet. */
internal class Tunnel(node: Node, peer: Peer) {
    val peerId = peer.id
    val sent = AtomicLong()
    private val server = ServerSocket(0, 8, loopback)
    private val open = CopyOnWriteArrayList<AutoCloseable>()
    val port: Int = server.localPort

    init {
        val key = node.requireKey()
        background("tunnel-${peer.name}") {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                background("tunnel-connect") {
                    try {
                        val channel = SecureChannel.connect(peer.host, peer.port, key, 'R', 5000)
                        channel.readTimeout(0)
                        open += client
                        open += channel
                        bridge(client, channel, sent)
                    } catch (e: Exception) {
                        node.log("Tunnel zu ${peer.name}: ${e.message}")
                        client.close()
                    }
                }
            }
        }
    }

    fun close() {
        server.close()
        open.forEach { runCatching { it.close() } }
    }
}

/** Verbindet beide Seiten, bis eine auflegt. */
internal fun bridge(socket: Socket, channel: SecureChannel, sent: AtomicLong? = null) {
    socket.tcpNoDelay = true
    val back = background("bridge") {
        pump(channel.input, socket.getOutputStream())
        socket.close()
    }
    pump(socket.getInputStream(), channel.output, sent)
    channel.close()
    socket.close()
    back.join(2000)
}

private fun pump(from: InputStream, to: OutputStream, count: AtomicLong? = null) {
    val buffer = ByteArray(64 * 1024)
    try {
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return
            to.write(buffer, 0, n)
            to.flush()
            count?.addAndGet(n.toLong())
        }
    } catch (_: Exception) {
        // Eine Seite hat aufgelegt.
    }
}
