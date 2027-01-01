package de.buendel.core

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Ein anderes Gerät im Bündel. */
internal class Peer(
    val id: String,
    @Volatile var name: String,
    @Volatile var host: String,
    @Volatile var port: Int,
) {
    @Volatile var info: NodeInfo? = null
    @Volatile var seen = 0L
    val online: Boolean get() = info != null && System.nanoTime() - seen < 10_000_000_000
    val address get() = "$host:$port"
}

/** Ein Gerät im Bündel: findet die anderen, startet Modelle, beantwortet Fragen und bedient die Oberfläche. */
class Node(
    internal val platform: Platform,
    private val port: Int = PORT,
    private val catalog: List<ModelSpec> = Catalog.models,
) {
    private val configFile = File(platform.dataDir.apply { mkdirs() }, "buendel.json")

    @Volatile private var config = runCatching { json.decodeFromString(Config.serializer(), configFile.readText()) }.getOrElse { Config(share = platform.defaultShare) }
    @Volatile private var key: BundleKey? = null

    internal val store = ModelStore(platform.dataDir, catalog, platform::sharedModels, Catalog.pictures.parts, platform::log)
    internal val helper = Helper(this)
    internal val chat = Chat(this)
    internal val studio = Studio(this, File(platform.dataDir, "bilder"))
    private val lineup = Lineup(catalog)
    private val api = Api(this)
    internal val programs = Programs(this)
    internal val updater = platform.updates?.let { Updater(it, File(platform.dataDir, "update"), platform::log) }

    @Volatile internal var session: Session? = null
        private set

    private val peers = ConcurrentHashMap<String, Peer>()
    private class Stranger(val name: String, val tag: String, val host: String, val port: Int, val seen: Long)
    private val strangers = ConcurrentHashMap<String, Stranger>()

    private val pool = Executors.newCachedThreadPool { Thread(it, "buendel").apply { isDaemon = true } }
    private lateinit var server: ServerSocket
    private lateinit var discovery: Discovery
    @Volatile private var running = false
    private var wasBusy = false

    val id: String get() = config.id
    val name: String get() = config.name.ifBlank { platform.defaultName }
    val active: Boolean get() = session != null || helper.job != null || store.loading() || studio.working || studio.busy

    /** Damit weist sich die Oberfläche auf diesem Gerät aus. */
    val localToken = randomToken()

    fun log(message: String) = platform.log(message)

    // ---- Leben ----

    fun start() {
        configFile.writeText(json.encodeToString(Config.serializer(), config))
        server = try {
            ServerSocket(port, 50)
        } catch (e: BindException) {
            throw IOException("Der Anschluss $port ist belegt. Läuft Bündel schon?", e)
        }
        running = true
        EngineProcess.open()
        config.code?.let(::adopt)
        discovery = Discovery(
            beacon = { Beacon(id, name, port, key?.tag ?: "") },
            known = { peers.values.mapNotNull { runCatching { InetAddress.getByName(it.host) }.getOrNull() } },
            heard = ::heard,
        ).also { it.start() }
        background("accept") {
            while (running) {
                val socket = try { server.accept() } catch (_: IOException) { continue }
                pool.execute { serve(socket) }
            }
        }
        background("karte") {
            freshCard()
            studio.tidy()
        }
        updater?.let {
            background("updates") {
                while (running) {
                    // Ohne Internet nach zehn Minuten noch einmal, sonst reicht es alle sechs Stunden.
                    val answered = runCatching { it.look() }.isSuccess
                    Thread.sleep(if (answered) 6 * 3_600_000L else 600_000L)
                }
            }
        }
        background("peers") {
            while (running) {
                refreshPeers()
                Thread.sleep(3000)
            }
        }
        background("tidy") {
            var round = 0
            while (running) {
                helper.tidy()
                if (round++ % 10 == 0 && !active) store.settle()
                if (active != wasBusy) {
                    wasBusy = active
                    platform.busy(wasBusy)
                }
                Thread.sleep(1000)
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        discovery.stop()
        server.close()
        session?.stop()
        session = null
        helper.stop()
        EngineProcess.close()
        platform.busy(false)
    }

    @Synchronized
    private fun configure(change: Config.() -> Config) {
        config = config.change()
        val fresh = File(configFile.path + ".neu")
        fresh.writeText(json.encodeToString(Config.serializer(), config))
        if (!fresh.renameTo(configFile)) {
            configFile.writeText(fresh.readText())
            fresh.delete()
        }
    }

    // ---- Bündel ----

    internal fun requireKey(): BundleKey = key ?: throw HttpError(409, "Dieses Gerät gehört noch zu keinem Bündel.")

    private fun adopt(code: String) {
        key = BundleKey.derive(code)
        config.known.forEach { (id, address) ->
            peers.getOrPut(id) { Peer(id, "Gerät", address.substringBeforeLast(':'), address.substringAfterLast(':').toInt()) }
        }
    }

    internal fun createBundle() {
        if (key != null) throw HttpError(409, "Dieses Gerät ist schon in einem Bündel.")
        val code = BundleCode.generate()
        configure { copy(code = code, known = emptyMap()) }
        adopt(code)
    }

    /** Tritt nur bei, wenn wirklich ein Gerät mit diesem Code antwortet. Ein Tippfehler fällt so sofort auf. */
    internal fun joinBundle(rawCode: String, address: String?) {
        if (key != null) throw HttpError(409, "Dieses Gerät ist schon in einem Bündel.")
        val code = BundleCode.normalize(rawCode)
            ?: throw HttpError(400, "Der Code hat zehn Zeichen. I, O, 0 und 1 kommen darin nicht vor.")
        val wanted = BundleKey.derive(code)
        val friend = if (!address.isNullOrBlank()) {
            greet(address, wanted)
        } else {
            val deadline = System.nanoTime() + 7_000_000_000
            var found: Stranger? = null
            while (found == null && System.nanoTime() < deadline) {
                found = strangers.values.firstOrNull { it.tag == wanted.tag }
                if (found == null) Thread.sleep(200)
            }
            found?.let { greet(it.host, it.port, wanted) } ?: throw HttpError(
                404, "Hier antwortet kein Gerät mit diesem Code. Prüfe den Code und ob beide Geräte im selben WLAN sind.",
            )
        }
        configure { copy(code = code, known = mapOf(friend.id to friend.address)) }
        key = wanted
        peers[friend.id] = friend
    }

    internal fun leaveBundle() {
        stopSession()
        helper.stop()
        key = null
        peers.clear()
        configure { copy(code = null, known = emptyMap()) }
    }

    internal fun addPeer(address: String) {
        val friend = greet(address, requireKey())
        if (friend.id == id) throw HttpError(400, "Das ist die Adresse dieses Geräts.")
        peers[friend.id] = friend
        remember()
    }

    internal fun forgetPeer(id: String) {
        peers.remove(id)
        remember()
    }

    private fun greet(address: String, key: BundleKey): Peer {
        val plain = address.trim().removePrefix("http://").trimEnd('/')
        return greet(plain.substringBefore(':'), plain.substringAfter(':', "").toIntOrNull() ?: PORT, key)
    }

    private fun greet(host: String, port: Int, key: BundleKey): Peer {
        val info = try {
            PeerClient.open(host, port, key, "GET", "/peer/status").use { json.decodeFromString(NodeInfo.serializer(), it.text()) }
        } catch (e: WrongCodeException) {
            throw HttpError(403, "Unter $host antwortet ein Gerät, aber es hat einen anderen Code.")
        } catch (e: Exception) {
            throw HttpError(404, "Unter $host antwortet kein Bündel. Ist die App dort offen und im selben Bündel?")
        }
        return Peer(info.id, info.name, host, port).also {
            it.info = info
            it.seen = System.nanoTime()
        }
    }

    private fun heard(beacon: Beacon, host: String) {
        if (beacon.id == id) return
        val mine = key
        if (mine == null || beacon.tag != mine.tag) {
            strangers[beacon.id] = Stranger(beacon.name.take(40), beacon.tag, host, beacon.port, System.nanoTime())
            return
        }
        strangers.remove(beacon.id)
        val known = peers[beacon.id]
        if (known == null) {
            peers[beacon.id] = Peer(beacon.id, beacon.name.take(40), host, beacon.port)
            pool.execute { peers[beacon.id]?.let(::poll) }
        } else if (!known.online) {
            known.host = host
            known.port = beacon.port
        }
    }

    internal fun peers(): List<Peer> = peers.values.sortedBy { it.name }

    /** Geräte, die für die Sitzung [session] rechnen können. */
    internal fun helpers(session: String): List<Peer> = peers().filter {
        val info = it.info
        it.online && info != null && info.engine == ENGINE_VERSION && info.studio?.busy != true && (info.job == null || info.job.session == session)
    }

    internal fun refreshPeers() {
        val waiting = peers.values.map { pool.submit { poll(it) } }
        waiting.forEach { runCatching { it.get(6, TimeUnit.SECONDS) } }
        remember()
    }

    private fun poll(peer: Peer) {
        val key = key ?: return
        try {
            val info = PeerClient.open(peer.host, peer.port, key, "GET", "/peer/status", connectMs = 2500, readMs = 4000).use {
                json.decodeFromString(NodeInfo.serializer(), it.text())
            }
            if (info.id != peer.id) return
            peer.info = info
            peer.name = info.name
            peer.seen = System.nanoTime()
        } catch (_: Exception) {
            // Nach zehn Sekunden ohne Antwort gilt das Gerät als offline.
        }
    }

    private fun remember() {
        val known = peers.values.filter { it.info != null || it.id in config.known }.associate { it.id to it.address }
        if (known != config.known && key != null) configure { copy(known = known) }
    }

    internal fun open(
        peer: Peer, method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap(),
        readMs: Int = 15_000, attach: (AutoCloseable) -> Unit = {},
    ) = PeerClient.open(peer.host, peer.port, requireKey(), method, path, body, headers, readMs = readMs, attach = attach)

    internal fun call(peer: Peer, method: String, path: String, body: String? = null, readMs: Int = 15_000): String =
        open(peer, method, path, body, readMs = readMs).use {
            val text = it.text()
            if (it.status != 200) throw IOException("${peer.name}: ${runCatching { json.decodeFromString(Failure.serializer(), text).error }.getOrDefault("Fehler ${it.status}")}")
            text
        }

    /** Geräte, von denen sich das Modell über das WLAN kopieren lässt. */
    internal fun sources(spec: ModelSpec): List<Source> = peers()
        .filter { it.online && (it.info?.models?.contains(spec.id) == true || spec in Catalog.pictures.parts && it.info?.studio?.installed == true) }
        .map { peer ->
            Source(peer.name) { offset ->
                val response = open(peer, "GET", "/peer/model/${spec.id}", headers = mapOf("X-Offset" to "$offset"), readMs = 30_000)
                if (response.status != 200) response.use { throw IOException("${peer.name} gibt das Modell nicht her.") }
                object : java.io.FilterInputStream(response.body) {
                    override fun close() = response.close()
                }
            }
        }

    // ---- Betrieb ----

    @Synchronized
    internal fun run(modelId: String, wanted: Mode?, even: Boolean) {
        val spec = store.spec(modelId)
        // Was hier ganz hineinpasst, läuft hier am schnellsten, und die anderen Geräte helfen im Team.
        val mode = wanted ?: if (Planner.fitsAlone(spec.bytes, info().slot)) Mode.TEAM else Mode.SPLIT
        stopped = false
        if (config.lastModel != modelId) configure { copy(lastModel = modelId) }
        if (mode == Mode.TEAM) {
            if (config.team != modelId) configure { copy(team = modelId) }
            // Ist ein PC da, der leiten kann, hilft das Handy mit diesem Modell.
            if (wanted == null && platform.kind != "pc") teamLeader()?.let { boss -> if (boss.kind == "pc") return hand(boss) }
        }
        // Es gibt immer nur ein Bündel in Betrieb. Der letzte Start gewinnt.
        stopSession()
        helper.stop()
        peers().filter { it.online && it.info?.session != null }.forEach { peer ->
            runCatching { call(peer, "POST", "/peer/stop") }.onFailure { log("${peer.name} hört nicht auf: ${it.message}") }
        }
        refreshPeers()
        session = Session(this, spec, mode, even).also { it.start() }
    }

    // ---- Team ----

    private fun devices() = listOf(info()) + peers().filter { it.online && it.info?.engine == ENGINE_VERSION }.map { it.info!! }

    private fun teamLeader() = lineup.leader(devices())

    /** Das Modell, mit dem ein Gerät im Team arbeitet. */
    internal fun teamPick(info: NodeInfo): ModelSpec? = lineup.pick(info, devices().flatMap { it.models }.toSet())

    /** Startet das Team auf dem Gerät, das es leiten soll. */
    internal fun startTeam() {
        refreshPeers()
        val boss = teamLeader() ?: throw HttpError(409, "Noch hat kein Gerät ein Modell, mit dem es das Team leiten kann. Lade zuerst eins.")
        if (boss.id == id) lead() else hand(boss)
    }

    private fun hand(boss: NodeInfo) {
        val peer = peers().firstOrNull { it.id == boss.id } ?: throw HttpError(409, "${boss.name} ist gerade nicht verbunden.")
        call(peer, "POST", "/peer/team/start", "{}")
        refreshPeers()
    }

    internal fun lead() {
        val spec = lineup.pick(info()) ?: throw HttpError(409, "Auf $name fehlt noch ein Modell, das hineinpasst.")
        run(spec.id, Mode.TEAM, false)
    }

    /** Gibt einem Gerät im Bündel ein Modell für das Team. Liegt es dort noch nicht, wird es geladen. Null heißt: das passendste. */
    internal fun choose(device: String, modelId: String?) {
        if (device != id) {
            val peer = peers().firstOrNull { it.id == device && it.online } ?: throw HttpError(409, "Dieses Gerät ist gerade nicht verbunden.")
            call(peer, "POST", "/peer/team/model", json.encodeToString(ModelChoice.serializer(), ModelChoice(device, modelId)))
            return refreshPeers()
        }
        val spec = modelId?.let(store::spec)
        if (spec != null && !Planner.fitsAlone(spec.bytes, info().slot)) throw HttpError(409, "${spec.name} ist für $name zu groß.")
        configure { copy(team = modelId) }
        if (spec != null && !store.has(spec)) store.start(spec) { sources(spec) }
        val running = session?.takeIf { it.mode == Mode.TEAM } ?: return
        val next = lineup.pick(info())
        if (next != null && next != running.spec) run(next.id, Mode.TEAM, false)
    }

    internal fun measured(modelId: String, perSecond: Double) = configure { copy(speeds = speeds + (modelId to perSecond)) }

    @Synchronized
    internal fun stopSession() {
        session?.stop()
        session = null
    }

    /** Beendet das Bündel, egal auf welchem Gerät es läuft. */
    internal fun stopAnywhere() {
        stopped = true
        if (session != null) return stopSession()
        peers().filter { it.online && it.info?.session != null }.forEach { call(it, "POST", "/peer/stop") }
        refreshPeers()
    }

    /** So viele Antworten schreibt die Engine auf diesem Gerät gerade. */
    internal val answering = AtomicInteger()

    /** Wahr, wenn auf diesem Gerät ein Sprachmodell Speicher belegt. */
    internal val computing: Boolean get() = session != null || helper.job != null

    /**
     * Das Sprachmodell macht Platz für ein Bild. Es kommt von selbst wieder, sobald [Studio.busy] vorbei ist.
     * Falsch, solange noch eine Antwort läuft. Die darf erst fertig werden.
     */
    internal fun makeRoom(): Boolean {
        session?.let { return it.pause() }
        val job = helper.job ?: return true
        if (job.mode == Mode.TEAM) {
            // Der Chef nimmt dieses Gerät danach wieder ins Team.
            if (answering.get() > 0) return false
            helper.stop(job.session)
            return true
        }
        val chief = peers().firstOrNull { it.id == job.chief && it.online } ?: return true.also { helper.stop(job.session) }
        val answer = open(chief, "POST", "/peer/pause", json.encodeToString(PauseRequest.serializer(), PauseRequest(job.session))).use { if (it.status == 200) it.text() else null }
            ?: throw HttpError(409, "Dieses Gerät rechnet am Sprachmodell von ${chief.name} mit. Beende es dort oder bringe Bündel auf ${chief.name} auf den neuesten Stand.")
        return json.decodeFromString(PauseAnswer.serializer(), answer).paused.also { if (it) helper.stop(job.session) }
    }

    /**
     * So viel lässt das laufende Sprachmodell auf der Karte übrig. Gerechnet, nicht gemessen: Windows lagert bei Bedarf
     * aus und meldet deshalb Platz, der dann quälend langsam ist.
     */
    internal fun cardBesideModel(): Long {
        val now = session?.takeIf { helper.job == null } ?: return 0
        return (card?.free ?: 0) - now.spec.bytes - now.spec.cache(now.info.context) - (512L shl 20)
    }

    /** Die Karte, wie sie gerade ist, auch wenn ein Modell darauf liegt. */
    internal fun anyCard(): Card? = if (config.card) platform.card() else null

    internal fun releaseHelpers(session: String) {
        // Jetzt merken: Beim Verlassen des Bündels ist der Schlüssel gleich danach weg.
        val key = key ?: return
        peers().filter { it.online }.forEach { peer ->
            pool.execute {
                runCatching { PeerClient.open(peer.host, peer.port, key, "POST", "/peer/release", """{"session":"$session"}""").use { it.text() } }
            }
        }
    }

    // ---- Auskunft ----

    fun info(): NodeInfo {
        val power = platform.power()
        val total = platform.ramTotal()
        return NodeInfo(
            id = id, name = name, chip = platform.chip, kind = platform.kind, engine = ENGINE_VERSION,
            ramTotal = total, ramFree = platform.ramFree(), budget = total / 100 * config.share, diskFree = store.freeDisk(),
            battery = power.battery, charging = power.charging, thermal = power.thermal,
            models = store.installed(), downloads = store.downloads(), job = helper.job, session = session?.info,
            card = card?.takeIf { config.card && it.room > 0 }?.let { CardInfo(it.name, it.room) },
            studio = studio.info(), leads = true, team = config.team, speeds = config.speeds,
        )
    }

    /** Die Grafikkarte, wie sie zuletzt aussah, als dieses Gerät nicht rechnete. */
    @Volatile private var card: Card? = null

    /** Sieht kurz vor dem Rechnen nach, wie viel Platz auf der Karte gerade ist. Null, wenn sie nicht mitrechnen kann oder soll. */
    internal fun freshCard(): Card? {
        card = platform.card()
        return card?.takeIf { config.card && it.room > 0 }
    }

    /** Ein fertiges Bild auf diesem Gerät. */
    fun picture(id: String): File? = studio.picture(id)

    /** Ein Satz für die Benachrichtigung. */
    fun describe(): String {
        val load = store.downloads().firstOrNull { it.phase == "loading" || it.phase == "checking" }
        val running = currentSession()
        val model = running?.let { now -> catalog.firstOrNull { it.id == now.modelId }?.name } ?: ""
        return when {
            studio.busy -> "Rechnet ein Bild"
            studio.working -> "Wartet auf ein Bild"
            helper.job?.phase == Phase.READY && helper.job?.mode == Mode.TEAM -> "Hilft im Team"
            running?.phase == Phase.READY && helper.job != null -> "Rechnet mit an $model"
            running?.phase == Phase.READY -> "$model läuft auf ${running.members.size.let { if (it == 1) "einem Gerät" else "$it Geräten" }}"
            load != null -> "Lädt ein Modell, ${load.done * 100 / load.total} %"
            running?.phase == Phase.STARTING -> "$model startet"
            else -> "Bereit"
        }
    }

    internal fun currentSession(): SessionInfo? =
        session?.info ?: peers().firstOrNull { it.online && it.info?.session != null }?.info?.session

    internal fun state(local: Boolean): UiState {
        val self = info()
        val now = System.nanoTime()
        val slots = listOf(self.slot) + peers().filter { it.online && it.info?.engine == ENGINE_VERSION }.map { it.info!!.slot }
        val best = catalog.lastOrNull { Planner.fit(it.bytes, slots) != Fit.NO }
        return UiState(
            self = self,
            local = local,
            code = config.code?.takeIf { local }?.let(BundleCode::pretty),
            address = Discovery.lanAddress(platform.kind == "pc")?.let { "$it:$port" },
            peers = peers().map { PeerView(it.id, it.name, it.address, it.online, it.info?.let { i -> i.engine == ENGINE_VERSION } ?: true, it.info) },
            nearby = strangers.values.filter { now - it.seen < 12_000_000_000 }.map { it.name }.sorted(),
            session = currentSession(),
            models = catalog.map { spec ->
                ModelView(
                    spec.id, spec.name, spec.maker, spec.params, spec.bytes, spec.note,
                    installed = spec.id in self.models, fit = Planner.fit(spec.bytes, slots),
                    alone = Planner.fitsAlone(spec.bytes, self.slot),
                    missing = Planner.missing(spec.bytes, slots),
                    recommended = spec === best, download = self.downloads.firstOrNull { it.modelId == spec.id }, partial = store.partial(spec),
                )
            },
            studio = studio.view(),
            team = devices().let { all ->
                val around = all.flatMap { it.models }.toSet()
                TeamView(lineup.leader(all)?.id, all.map { TeamPart(it.id, lineup.pick(it, around)?.id, it.team != null, lineup.best(it)?.id, lineup.fitting(it).map(ModelSpec::id)) })
            },
            pc = if (local) PcAccess(config.pcAccess, api.pin, config.apiKey) else null,
            card = card?.let { CardView(it.name, config.card) },
            update = updater?.info?.takeIf { local },
            share = config.share,
            cacheBytes = helper.cacheBytes(),
        )
    }

    internal fun settings(change: SettingsRequest) {
        change.share?.let { if (it !in 30..75) throw HttpError(400, "Erlaubt sind 30 bis 75 Prozent.") }
        if (change.pcAccess != null) api.resetPin()
        configure {
            copy(
                name = change.name?.trim()?.take(40) ?: name,
                share = change.share ?: share,
                card = change.card ?: card,
                pcAccess = change.pcAccess ?: pcAccess,
            )
        }
    }

    internal val pcAccess get() = config.pcAccess
    internal val apiKey get() = config.apiKey
    internal val lastModel get() = config.lastModel

    /** Wahr, nachdem jemand das Modell von Hand beendet hat. */
    @Volatile internal var stopped = false
        private set

    // ---- Verbindungen ----

    private fun serve(socket: Socket) {
        try {
            socket.use {
                socket.tcpNoDelay = true
                socket.soTimeout = 15_000
                val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
                input.mark(8)
                val start = ByteArray(4)
                input.readExactly(start, 4)
                if (start.contentEquals(SecureChannel.MAGIC)) {
                    val (target, channel) = SecureChannel.accept(socket, input, key ?: return)
                    if (target == 'R') return helper.attach(channel)
                    val secure = BufferedInputStream(channel.input, 64 * 1024)
                    handle(Request.read(secure, socket.inetAddress) ?: return, channel.output, Trust.PEER) {
                        channel.readTimeout(1)
                        hungUp(channel.input)
                    }
                } else {
                    input.reset()
                    val output = socket.getOutputStream()
                    val request = Request.read(input, socket.inetAddress) ?: return
                    if (request.header("expect")?.lowercase() == "100-continue") output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                    handle(request, output, null) {
                        socket.soTimeout = 1
                        hungUp(input)
                    }
                }
            }
        } catch (_: IOException) {
            // Die Gegenseite hat aufgelegt.
        } catch (e: Exception) {
            log("Anfrage gescheitert: $e")
        }
    }

    /** Nach der Anfrage kommt nichts mehr. Endet die Leitung trotzdem, hat die Gegenseite aufgelegt. */
    private fun hungUp(input: java.io.InputStream): Boolean = try {
        input.read() < 0
    } catch (_: java.net.SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private fun handle(request: Request, output: java.io.OutputStream, trust: Trust?, gone: () -> Boolean) {
        request.trust = trust ?: api.trust(request)
        val exchange = Exchange(request, output, gone)
        try {
            api.route(exchange)
        } catch (e: IOException) {
            if (exchange.started) throw e
            exchange.json(json.encodeToString(Failure.serializer(), Failure(e.message ?: "Fehler")), 502)
        } catch (e: HttpError) {
            if (!exchange.started) exchange.json(json.encodeToString(Failure.serializer(), Failure(e.message!!)), e.status)
        } catch (e: kotlinx.serialization.SerializationException) {
            if (!exchange.started) exchange.json(json.encodeToString(Failure.serializer(), Failure("Die Anfrage ist unvollständig.")), 400)
        }
    }

    companion object {
        const val PORT = 8765
    }
}

@kotlinx.serialization.Serializable
internal data class Failure(val error: String)
