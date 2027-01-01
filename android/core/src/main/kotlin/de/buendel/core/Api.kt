package de.buendel.core

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class SettingsRequest(val name: String? = null, val share: Int? = null, val card: Boolean? = null, val pcAccess: Boolean? = null)

@Serializable
private data class JoinRequest(val code: String, val address: String? = null)

@Serializable
private data class RunRequest(val modelId: String, val mode: Mode? = null, val even: Boolean = false)

/** Welches Modell ein Gerät im Team nimmt. Ohne [model] das passendste. */
@Serializable
internal data class ModelChoice(val device: String, val model: String? = null)

@Serializable
private data class AddressRequest(val address: String)

@Serializable
private data class LoginRequest(val pin: String)

@Serializable
private data class ReleaseRequest(val session: String)

/** Alle Adressen, die ein Gerät beantwortet, und wer sie benutzen darf. */
internal class Api(private val node: Node) {
    private val browsers = ConcurrentHashMap.newKeySet<String>()
    private var failures = 0
    private var lockedUntil = 0L

    @Volatile var pin = newPin()
        private set

    private fun newPin() = "%06d".format(random.nextInt(1_000_000))

    fun resetPin() {
        pin = newPin()
        browsers.clear()
    }

    fun trust(request: Request): Trust {
        val token = request.bearer ?: return Trust.NONE
        val here = request.remote?.isLoopbackAddress == true
        return when {
            here && same(token, node.localToken) -> Trust.LOCAL
            // Programme auf demselben Gerät dürfen mit Schlüssel immer. Aus dem Netz nur, wenn es erlaubt ist.
            (here || node.pcAccess) && same(token, node.apiKey) -> Trust.API
            node.pcAccess && token in browsers -> Trust.BROWSER
            else -> Trust.NONE
        }
    }

    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    fun route(exchange: Exchange) {
        val request = exchange.request
        val path = request.path
        val program = Programs.address(path)
        if (request.trust != Trust.PEER && request.remote?.isLoopbackAddress != true && !node.pcAccess) {
            throw HttpError(403, "Der Zugriff im Browser ist ausgeschaltet. Schalte ihn in der App unter Einstellungen ein.")
        }
        when {
            path.startsWith("/peer/") -> need(request, Trust.PEER) { peer(exchange, path.removePrefix("/peer/")) }
            path == "/api/login" -> login(exchange)
            path.startsWith("/api/") -> need(request, Trust.LOCAL, Trust.BROWSER) { ui(exchange, "${request.method} ${path.removePrefix("/api/")}") }
            program != null -> node.programs.serve(exchange, program)
            request.method == "GET" || request.method == "HEAD" -> asset(exchange, path)
            else -> throw HttpError(404, "Diese Adresse gibt es nicht.")
        }
    }

    private inline fun need(request: Request, vararg allowed: Trust, block: () -> Unit) {
        if (request.trust !in allowed) throw HttpError(401, "Bitte zuerst anmelden.")
        block()
    }

    private fun <T> Exchange.read(type: DeserializationStrategy<T>): T = json.decodeFromString(type, request.text())
    private fun Exchange.ok() = json("{}")

    // ---- Oberfläche ----

    private fun ui(exchange: Exchange, route: String) {
        val request = exchange.request
        val local = request.trust == Trust.LOCAL
        fun ownerOnly() {
            if (!local) throw HttpError(403, "Das geht nur direkt auf dem Gerät.")
        }
        val modelId = route.substringAfter("models/", "").substringBefore('/')
        when {
            route == "GET state" -> return exchange.json(json.encodeToString(UiState.serializer(), node.state(local)))
            route == "POST ask" -> return ask(exchange)
            route == "POST paint" -> return paint(exchange) { order, tell ->
                // Die Oberfläche nennt nur den Namen der Vorlage. Sie liegt schon hier.
                node.studio.paint(order.copy(sample = order.sample?.let(node.studio::sample)), tell = tell)
            }
            route == "POST pictures" -> return exchange.json("""{"id":"${node.studio.add(request.text(PICTURE_LIMIT))}"}""")
            route == "POST studio/load" -> node.studio.load(exchange.read(StudioTarget.serializer()).device)
            route == "POST studio/pause" -> node.studio.pause(exchange.read(StudioTarget.serializer()).device)
            route == "DELETE studio" -> { ownerOnly(); node.studio.delete() }
            route.startsWith("GET pictures/") -> {
                val file = node.studio.picture(route.substringAfter("pictures/")) ?: throw HttpError(404, "Dieses Bild gibt es nicht mehr.")
                return exchange.bytes(200, "image/png", file.readBytes())
            }
            route.startsWith("DELETE pictures/") -> node.studio.forget(route.substringAfter("pictures/"))
            route == "POST run" -> exchange.read(RunRequest.serializer()).let { node.run(it.modelId, it.mode, it.even) }
            route == "POST team" -> node.startTeam()
            route == "POST team/model" -> exchange.read(ModelChoice.serializer()).let { node.choose(it.device, it.model) }
            route == "POST stop" -> node.stopAnywhere()
            route == "POST models/$modelId/load" -> node.store.spec(modelId).let { spec -> node.store.start(spec) { node.sources(spec) } }
            route == "POST models/$modelId/pause" -> node.store.cancel(modelId)
            route == "DELETE models/$modelId" -> {
                ownerOnly()
                val spec = node.store.spec(modelId)
                if (node.session?.spec == spec || node.helper.job?.mode == Mode.TEAM) {
                    throw HttpError(409, "Das Modell wird gerade benutzt. Beende erst das Bündel.")
                }
                node.store.delete(spec)
            }
            route == "POST bundle" -> { ownerOnly(); node.createBundle() }
            route == "POST bundle/join" -> { ownerOnly(); exchange.read(JoinRequest.serializer()).let { node.joinBundle(it.code, it.address) } }
            route == "DELETE bundle" -> { ownerOnly(); node.leaveBundle() }
            route == "POST peers" -> { ownerOnly(); node.addPeer(exchange.read(AddressRequest.serializer()).address) }
            route.startsWith("DELETE peers/") -> { ownerOnly(); node.forgetPeer(route.substringAfter("peers/")) }
            route == "POST settings" -> { ownerOnly(); node.settings(exchange.read(SettingsRequest.serializer())) }
            route == "POST update/look" -> { ownerOnly(); node.updater?.look() }
            route == "POST update" -> { ownerOnly(); node.updater?.start() }
            route == "DELETE cache" -> { ownerOnly(); node.helper.clearCache() }
            else -> throw HttpError(404, "Diese Adresse gibt es nicht.")
        }
        exchange.ok()
    }

    private fun ask(exchange: Exchange) {
        val question = exchange.read(AskRequest.serializer())
        flow(exchange, ChatEvent.serializer(), { ChatEvent("error", it) }) { send -> node.chat.ask(question, send) }
    }

    private fun paint(exchange: Exchange, work: (PaintRequest, (PaintEvent) -> Unit) -> PaintEvent) {
        val order = json.decodeFromString(PaintRequest.serializer(), exchange.request.text(PICTURE_LIMIT))
        flow(exchange, PaintEvent.serializer(), { PaintEvent("error", it) }) { send -> send(work(order, send)) }
    }

    /** Schickt Ereignisse, sobald sie da sind. Scheitert es davor, kommt eine gewöhnliche Fehlermeldung. */
    private fun <T> flow(exchange: Exchange, type: KSerializer<T>, error: (String) -> T, work: ((T) -> Unit) -> Unit) {
        var sink: EventSink? = null
        fun send(event: T) {
            val target = sink ?: exchange.events().also { sink = it }
            target.send(json.encodeToString(type, event))
        }
        try {
            work(::send)
        } catch (e: Exception) {
            if (sink == null) throw if (e is HttpError) e else IOException(e.message)
            // Hat die Gegenseite aufgelegt, scheitert auch das. Dann ist nichts mehr zu tun.
            send(error(e.message ?: "Es ist etwas abgebrochen."))
        }
    }

    @Synchronized
    private fun login(exchange: Exchange) {
        if (!node.pcAccess) throw HttpError(403, "Der Zugriff im Browser ist ausgeschaltet. Schalte ihn in der App unter Einstellungen ein.")
        if (System.nanoTime() < lockedUntil) throw HttpError(429, "Zu viele Versuche. Warte eine Minute.")
        if (!same(exchange.read(LoginRequest.serializer()).pin.trim(), pin)) {
            if (++failures >= 5) {
                failures = 0
                lockedUntil = System.nanoTime() + 60_000_000_000
            }
            throw HttpError(401, "Die PIN stimmt nicht. Sie steht in der App unter Einstellungen.")
        }
        failures = 0
        val token = randomToken()
        browsers += token
        exchange.json("""{"token":"$token"}""")
    }

    private fun asset(exchange: Exchange, path: String) {
        val file = path.trimStart('/').ifEmpty { "index.html" }
        val type = TYPES[file.substringAfterLast('.')]
        val data = if (type == null || ".." in file) null else node.platform.asset(file)
        if (data == null) throw HttpError(404, "Diese Datei gibt es nicht.")
        exchange.bytes(200, type!!, data.use { it.readBytes() })
    }

    // ---- Andere Geräte ----

    private fun peer(exchange: Exchange, route: String) {
        when {
            route == "status" -> return exchange.json(json.encodeToString(NodeInfo.serializer(), node.info()))
            route == "ask" -> return ask(exchange)
            route == "paint" -> return paint(exchange, node.studio::draw)
            route == "studio/load" -> node.studio.load()
            route == "studio/pause" -> node.studio.pause()
            route == "pause" -> {
                val wanted = exchange.read(PauseRequest.serializer()).session
                val paused = node.session?.takeIf { it.id == wanted }?.pause() ?: true
                return exchange.json(json.encodeToString(PauseAnswer.serializer(), PauseAnswer(paused)))
            }
            route == "team/start" -> node.lead()
            route == "team/model" -> node.choose(node.id, exchange.read(ModelChoice.serializer()).model)
            route == "depict" -> {
                val text = if (node.session == null) null else node.chat.depict(exchange.read(DepictRequest.serializer()).idea)
                return exchange.json(json.encodeToString(DepictAnswer.serializer(), DepictAnswer(text)))
            }
            route == "worker" -> exchange.read(WorkerRequest.serializer()).let { node.helper.work(it, chiefOf(it.session)) }
            route == "solo" -> exchange.read(SoloRequest.serializer()).let {
                node.helper.think(it.session, chiefOf(it.session), node.store.spec(it.modelId))
            }
            route == "release" -> node.helper.stop(exchange.read(ReleaseRequest.serializer()).session)
            route == "stop" -> node.stopSession()
            route == "complete" -> return complete(exchange)
            route.startsWith("v1/") -> return node.programs.serveBundle(exchange, "/$route")
            route.startsWith("model/") -> return model(exchange, node.store.any(route.removePrefix("model/")))
            else -> throw HttpError(404, "Diese Adresse gibt es nicht. Ist die App auf beiden Geräten gleich neu?")
        }
        exchange.ok()
    }

    /** Wer den Auftrag gibt, muss ihn auch in seinem eigenen Status führen. */
    private fun chiefOf(session: String): String {
        if (node.session != null) throw HttpError(409, "Dieses Gerät führt selbst gerade ein Bündel.")
        // Wer gerade erst beigetreten ist, meldet sich hier erst nach ein paar Sekunden.
        val deadline = System.nanoTime() + 7_000_000_000
        while (true) {
            node.refreshPeers()
            node.peers().firstOrNull { it.info?.session?.id == session }?.let { return it.id }
            if (System.nanoTime() > deadline) throw HttpError(409, "Der Auftraggeber ist nicht zu finden.")
            Thread.sleep(300)
        }
    }

    private fun complete(exchange: Exchange) {
        val endpoint = node.helper.endpoint() ?: throw HttpError(409, "Das Modell ist hier noch nicht bereit.")
        node.answering.incrementAndGet()
        try {
            node.chat.local(endpoint, exchange.request.text()).use { connection ->
                val sink = exchange.events()
                connection.inputStream.bufferedReader().forEachLine { if (it.startsWith("data: ")) sink.send(it.substring(6)) }
            }
        } finally {
            node.answering.decrementAndGet()
        }
    }

    private fun model(exchange: Exchange, spec: ModelSpec) {
        if (!node.store.has(spec)) throw HttpError(404, "Das Modell liegt hier nicht.")
        val offset = exchange.request.header("x-offset")?.toLongOrNull() ?: 0
        if (offset !in 0 until spec.bytes) throw HttpError(416, "Diese Stelle gibt es nicht.")
        RandomAccessFile(node.store.file(spec), "r").use {
            it.seek(offset)
            exchange.stream(Channels.newInputStream(it.channel), spec.bytes - offset)
        }
    }

    private companion object {
        const val PICTURE_LIMIT = 16 shl 20
        val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
            "svg" to "image/svg+xml", "woff2" to "font/woff2", "png" to "image/png",
        )
    }
}
