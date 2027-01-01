package de.buendel.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Die Tür für andere Programme wie IntelliJ, Cursor, Codex oder Claude Code. Sie sprechen llama.cpp in seiner eigenen
 * OpenAI- und Anthropic-Schnittstelle an, mit Werkzeugen und eigenen Anweisungen, oder stellen Fragen über MCP.
 */
internal class Programs(private val node: Node) {

    fun serve(exchange: Exchange, path: String) = answering(exchange) {
        val request = exchange.request
        if (request.trust != Trust.API) throw HttpError(401, "Der Schlüssel fehlt oder stimmt nicht. Er steht in Bündel unter Einstellungen.")
        when {
            path == "/mcp" -> mcp(exchange)
            path == "/v1/models" -> exchange.json(models().toString())
            path.startsWith("/v1/models/") -> exchange.json(
                models().getValue("data").jsonArray.firstOrNull { it.jsonObject.text("id") == path.removePrefix("/v1/models/") }?.toString()
                    ?: throw HttpError(404, "Dieses Modell gibt es hier nicht."),
            )
            path in ENGINE_PATHS && request.method == "POST" -> relay(exchange, path)
            path == IMAGES && request.method == "POST" -> images(exchange)
            else -> throw HttpError(404, "Diese Adresse gibt es nicht.")
        }
    }

    /** Eine Anfrage, die ein anderes Gerät weiterreicht, weil das Modell hier läuft. */
    fun serveBundle(exchange: Exchange, path: String) = answering(exchange) {
        if (path !in ENGINE_PATHS) throw HttpError(404, "Diese Adresse gibt es nicht.")
        if (node.session == null) throw HttpError(503, NOTHING)
        relay(exchange, path)
    }

    /** Fehler in der Form, die OpenAI- und Anthropic-Programme verstehen. */
    private inline fun answering(exchange: Exchange, block: () -> Unit) {
        val (status, message) = try {
            return block()
        } catch (e: HttpError) {
            e.status to e.message!!
        } catch (e: IllegalArgumentException) {
            400 to "Die Anfrage ist unvollständig."
        } catch (e: IOException) {
            if (exchange.gone()) throw e
            502 to (e.message ?: "Die Antwort ist abgebrochen.")
        }
        val error = buildJsonObject {
            put("type", "error")
            putJsonObject("error") { put("type", if (status < 500) "invalid_request_error" else "server_error"); put("message", message); put("code", status) }
        }.toString()
        if (exchange.started) exchange.events().send(error) else exchange.json(error, status)
    }

    // ---- Modelle ----

    /** Läuft eins, antwortet immer dieses. Sonst stehen hier die geladenen, und das gewünschte startet bei der ersten Frage. */
    private fun models(): JsonObject {
        val session = node.currentSession()?.takeIf { it.phase != Phase.FAILED }
        val team = session != null && session.mode == Mode.TEAM && session.members.count { it.phase == Phase.READY } > 1
        val ids = if (session == null) node.store.installed() else listOfNotNull(session.modelId, (session.modelId + TEAM).takeIf { team })
        return buildJsonObject {
            put("object", "list")
            putJsonArray("data") {
                ids.forEach { id ->
                    add(buildJsonObject {
                        put("id", id); put("object", "model"); put("created", 0); put("owned_by", "buendel")
                        put("type", "model"); put("display_name", node.store.spec(id.removeSuffix(TEAM)).name + if (id.endsWith(TEAM)) " im Team" else "")
                        session?.let { put("context_length", it.context) }
                    })
                }
            }
        }
    }

    /** Wartet, bis ein Modell bereit ist. Läuft keins, startet das gewünschte oder das zuletzt benutzte. */
    private fun ready(wanted: String, task: Task<*>): SessionInfo {
        if (node.currentSession() == null) startUsual(wanted)
        while (true) {
            val session = node.currentSession() ?: throw HttpError(503, NOTHING)
            if (session.phase == Phase.READY) return session
            if (session.phase == Phase.FAILED) throw HttpError(503, session.error ?: "Das Modell startet nicht.")
            if (task.cancelled) throw IOException("Abgebrochen")
            Thread.sleep(200)
        }
    }

    @Synchronized
    private fun startUsual(wanted: String) {
        node.refreshPeers()
        if (node.currentSession() != null) return
        // Wer das Modell selbst beendet hat, will nicht, dass ein Programm es gleich wieder startet.
        if (node.stopped) throw HttpError(503, NOTHING)
        val installed = node.store.installed()
        val id = listOf(wanted, node.lastModel).firstOrNull { it in installed } ?: installed.singleOrNull() ?: throw HttpError(503, NOTHING)
        node.run(id, null, false)
    }

    // ---- OpenAI und Anthropic ----

    private fun relay(exchange: Exchange, path: String) {
        val body = json.parseToJsonElement(exchange.request.text(32 shl 20)).jsonObject
        val wanted = body.text("model")
        val waiting = Waiting(exchange, body.flag("stream"))
        if (path == CHAT && wanted.endsWith(TEAM) && (body["tools"] as? JsonArray).isNullOrEmpty()) return team(exchange, waiting, body)
        val upstream = waiting.until(Task { task ->
            val session = ready(wanted, task)
            open(path, prepare(path, body, session.context).toString(), task)
        })
        upstream.use { waiting.pass(it) }
    }

    private class Upstream(val status: Int, val type: String, val body: InputStream, private val end: AutoCloseable) : AutoCloseable by end

    private fun open(path: String, body: String, task: Task<*>): Upstream {
        val session = node.session
        if (session == null) {
            val chief = node.chat.readyChief() ?: throw HttpError(503, NOTHING)
            val answer = node.open(chief, "POST", "/peer$path", body, readMs = PATIENCE, attach = task::attach)
            return Upstream(answer.status, answer.type, answer.body, answer)
        }
        val engine = session.engine ?: throw HttpError(503, "Das Bündel ordnet sich gerade neu.")
        val http = URL("http://127.0.0.1:${engine.port}$path").openConnection() as HttpURLConnection
        task.attach { http.disconnect() }
        val data = body.toByteArray()
        http.connectTimeout = 3000
        http.readTimeout = PATIENCE
        http.doOutput = true
        http.setFixedLengthStreamingMode(data.size)
        http.setRequestProperty("Content-Type", "application/json")
        http.setRequestProperty("Authorization", "Bearer ${session.apiKey}")
        node.answering.incrementAndGet()
        val writing = AtomicBoolean(true)
        val end = AutoCloseable {
            http.disconnect()
            if (writing.getAndSet(false)) node.answering.decrementAndGet()
        }
        try {
            http.outputStream.use { it.write(data) }
            val status = http.responseCode
            val input = if (status < 400) http.inputStream else http.errorStream ?: ByteArrayInputStream(ByteArray(0))
            return Upstream(status, http.contentType ?: JSON, input, end)
        } catch (e: IOException) {
            end.close()
            throw e
        }
    }

    // ---- Bilder ----

    private fun images(exchange: Exchange) {
        val body = json.parseToJsonElement(exchange.request.text()).jsonObject
        val done = Waiting(exchange, false).until(Task { draw(PaintRequest(body.text("prompt"), Shape.like(body.text("size"))), it) })
        exchange.json(buildJsonObject {
            put("created", System.currentTimeMillis() / 1000)
            putJsonArray("data") { add(buildJsonObject { put("b64_json", base64(done)) }) }
        }.toString())
    }

    private fun draw(order: PaintRequest, task: Task<*>): File {
        val done = node.studio.paint(order, program = true, attach = task::attach) { if (task.cancelled) throw IOException("Abgebrochen") }
        return node.studio.picture(done.picture!!)!!
    }

    private fun base64(file: File) = Base64.getEncoder().encodeToString(file.readBytes())

    /** Der Leiter verteilt die Arbeit an die anderen Geräte. Das Programm sieht nur die fertige Antwort. */
    private fun team(exchange: Exchange, waiting: Waiting, body: JsonObject) {
        val model = waiting.until(Task { ready("", it) }).modelId + TEAM
        val messages = body.getValue("messages").jsonArray.map { Message(it.jsonObject.text("role"), plainText(it.jsonObject["content"])) }
        val id = "chatcmpl-${randomToken(8)}"
        fun part(kind: String, end: String?, name: String, content: JsonObject) = buildJsonObject {
            put("id", id); put("object", kind); put("created", System.currentTimeMillis() / 1000); put("model", model)
            putJsonArray("choices") {
                add(buildJsonObject { put("index", 0); put("finish_reason", end?.let(::JsonPrimitive) ?: JsonNull); put(name, content) })
            }
        }.toString()
        if (!body.flag("stream")) {
            val answer = waiting.until(Task { collect(AskRequest(messages, modern = true), it) })
            return exchange.json(part("chat.completion", "stop", "message", buildJsonObject { put("role", "assistant"); put("content", answer) }))
        }
        val sink = exchange.events()
        var signed = System.nanoTime()
        node.chat.ask(AskRequest(messages, modern = true)) { event ->
            if (event.type == "error") throw IOException(event.text)
            if (event.type == "text") {
                sink.send(part("chat.completion.chunk", null, "delta", buildJsonObject { put("role", "assistant"); put("content", event.text) }))
            } else if (System.nanoTime() - signed > 5_000_000_000) {
                signed = System.nanoTime()
                sink.sign()
            }
        }
        sink.send(part("chat.completion.chunk", "stop", "delta", buildJsonObject {}))
        sink.send("[DONE]")
    }

    private fun collect(request: AskRequest, task: Task<*>): String = buildString {
        node.chat.ask(request) {
            if (task.cancelled) throw IOException("Abgebrochen")
            if (it.type == "error") throw IOException(it.text)
            if (it.type == "text") append(it.text)
        }
    }.trim()

    // ---- MCP ----

    private fun mcp(exchange: Exchange) {
        val request = exchange.request
        if (request.method != "POST") throw HttpError(405, "Hier geht nur POST.")
        val message = json.parseToJsonElement(request.text(32 shl 20))
        if (message is JsonArray) {
            val answers = message.mapNotNull { call -> respond(call.jsonObject) { Task(it).get(PATIENCE.toLong()) } }
            return if (answers.isEmpty()) exchange.bytes(202, JSON, ByteArray(0)) else exchange.json(JsonArray(answers).toString())
        }
        val call = message.jsonObject
        val progress = ((call["params"] as? JsonObject)?.get("_meta") as? JsonObject)?.get("progressToken")
        val waiting = Waiting(exchange, "text/event-stream" in request.header("accept").orEmpty()) { sink, count ->
            // Damit das Programm nicht aufgibt, solange ein langsames Modell noch schreibt.
            if (progress == null) sink.sign()
            else sink.send(buildJsonObject {
                put("jsonrpc", "2.0"); put("method", "notifications/progress")
                putJsonObject("params") { put("progressToken", progress); put("progress", count); put("message", "Bündel arbeitet noch") }
            }.toString())
        }
        val answer = respond(call) { waiting.until(Task(it)) } ?: return exchange.bytes(202, JSON, ByteArray(0))
        if (exchange.started) exchange.events().send(answer.toString()) else exchange.json(answer.toString())
    }

    private fun respond(call: JsonObject, run: ((Task<JsonObject>) -> JsonObject) -> JsonObject): JsonObject? {
        val id = call["id"] ?: return null
        val params = call["params"] as? JsonObject
        val result = when (call.text("method")) {
            "initialize" -> buildJsonObject {
                put("protocolVersion", params?.text("protocolVersion")?.takeIf { it in MCP_VERSIONS } ?: MCP_VERSIONS.last())
                putJsonObject("capabilities") { putJsonObject("tools") {} }
                putJsonObject("serverInfo") { put("name", "buendel"); put("title", "Bündel"); put("version", "2.7") }
                put("instructions", "Bündel ist ein Sprachmodell, das ohne Cloud auf den eigenen Geräten des Nutzers läuft. Es kennt keine Dateien: Gib ihm im Feld kontext mit, was es wissen muss. Mit buendel_bild entstehen auch Bilder.")
            }
            "ping" -> buildJsonObject {}
            "tools/list" -> json.parseToJsonElement(TOOLS)
            "tools/call" -> run { task -> tool(params, task) }
            else -> null
        }
        return buildJsonObject {
            put("jsonrpc", "2.0"); put("id", id)
            if (result != null) put("result", result) else putJsonObject("error") { put("code", -32601); put("message", "Method not found") }
        }
    }

    private fun tool(params: JsonObject?, task: Task<*>): JsonObject {
        val arguments = params?.get("arguments") as? JsonObject ?: JsonObject(emptyMap())
        var failed = false
        var picture: File? = null
        val text = try {
            when (params?.text("name")) {
                "buendel_bild" -> {
                    val shape = SHAPES[arguments.text("format").lowercase()] ?: Shape.SQUARE
                    val file = draw(PaintRequest(arguments.text("beschreibung"), shape), task).also { picture = it }
                    "Das Bild liegt auf ${node.name} unter ${file.absolutePath}. Kopiere es dorthin, wo es gebraucht wird. Bündel löscht es nach ${Studio.KEEP_DAYS} Tagen."
                }
                "buendel_fragen" -> {
                    val question = arguments.text("frage").ifBlank { throw IOException("Das Feld frage fehlt.") }
                    val context = arguments.text("kontext")
                    ready("", task)
                    collect(AskRequest(listOf(Message("user", if (context.isBlank()) question else "$context\n\n---\n$question")), arguments.flag("gruendlich"), modern = true), task)
                }
                "buendel_status" -> status()
                "buendel_modelle" -> node.state(false).models.joinToString("\n") {
                    val state = if (it.installed) "geladen" else if (it.fit == Fit.NO) "zu groß für das Bündel" else "noch nicht geladen"
                    "${it.id}: ${it.name}, ${gigabytes(it.bytes)}, $state. ${it.note}"
                }
                "buendel_starten" -> {
                    val id = arguments.text("modell")
                    if (id !in node.store.installed()) throw IOException("$id ist auf diesem Gerät nicht geladen. Laden geht nur in Bündel unter Modelle.")
                    if (node.currentSession()?.let { it.modelId == id && it.phase != Phase.FAILED } != true) node.run(id, null, false)
                    ready(id, task)
                    status()
                }
                "buendel_beenden" -> "Das Modell ist beendet.".also { node.stopAnywhere() }
                else -> throw IOException("Dieses Werkzeug gibt es nicht.")
            }
        } catch (e: Exception) {
            failed = true
            e.message ?: "Fehler"
        }
        return buildJsonObject {
            putJsonArray("content") {
                picture?.let { add(buildJsonObject { put("type", "image"); put("data", base64(it)); put("mimeType", "image/png") }) }
                add(buildJsonObject { put("type", "text"); put("text", text) })
            }
            put("isError", failed)
        }
    }

    private fun status(): String {
        val devices = (listOf(node.name) + node.peers().filter { it.online }.map { it.name }).joinToString()
        val studio = node.studio.view()
        val painter = studio.places.firstOrNull()
        val pictures = if (painter == null) "" else if (painter.info.installed) " Bilder rechnet ${painter.device}." else " Für Bilder fehlt auf ${painter.device} noch das Bildmodell."
        val session = node.currentSession() ?: return "Geräte: $devices. Es läuft kein Modell.$pictures"
        val phase = when (session.phase) {
            Phase.READY -> "ist bereit und überblickt ${session.context} Token"
            Phase.STARTING -> "startet gerade"
            Phase.FAILED -> "ist gescheitert: ${session.error}"
        }
        val helpers = session.members.filter { it.id != session.chief && it.phase == Phase.READY }.joinToString { "${it.name} mit ${it.model?.let(node.store::spec)?.name ?: "demselben Modell"}" }
        val team = if (session.mode != Mode.TEAM || helpers.isEmpty()) "" else " Es leitet das Team, die Aufgaben erledigen: $helpers."
        return "Geräte: $devices. ${node.store.spec(session.modelId).name} $phase.$team$pictures"
    }

    // ---- Warten ----

    /** Arbeit nebenher, die sich abbrechen lässt. */
    private class Task<T>(work: (Task<T>) -> T) {
        private val result = CompletableFuture<T>()
        private var open: AutoCloseable? = null

        @Volatile var cancelled = false
            private set

        init {
            background("programm") {
                try {
                    result.complete(work(this))
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                }
            }
        }

        /** Merkt sich die Leitung, auf der die Arbeit wartet. Ein Abbruch legt dort auf. */
        @Synchronized
        fun attach(line: AutoCloseable) {
            open = line
            if (cancelled) line.close()
        }

        @Synchronized
        fun cancel() {
            cancelled = true
            runCatching { open?.close() }
        }

        fun get(ms: Long): T = try {
            result.get(ms, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /**
     * Ein Programm wartet, oft minutenlang, weil ein Modell erst lange liest. Bei Antworten im Strom hält ein Lebenszeichen
     * die Leitung offen. Hat das Programm aufgelegt, hört auch das Modell auf und ist für die nächste Frage frei.
     */
    private class Waiting(
        private val exchange: Exchange, private val streams: Boolean, private val sign: (EventSink, Int) -> Unit = { sink, _ -> sink.sign() },
    ) {
        fun <T> until(task: Task<T>): T {
            var seconds = 0
            while (true) {
                try {
                    return task.get(1000)
                } catch (_: TimeoutException) {
                    seconds++
                }
                try {
                    if (exchange.gone()) throw IOException("Das Programm hat aufgelegt.")
                    if (streams && seconds % 5 == 0) sign(exchange.events(), seconds)
                } catch (e: IOException) {
                    task.cancel()
                    throw e
                }
            }
        }

        fun pass(from: Upstream) {
            when {
                !from.type.startsWith("text/event-stream") -> {
                    val body = from.body.readBytes()
                    if (exchange.started) exchange.events().send(body.decodeToString().replace("\n", " ")) else exchange.bytes(from.status, from.type, body)
                }
                else -> exchange.events().copy(from.body)
            }
        }
    }

    companion object {
        /** So lange darf ein Modell an einer Anfrage sitzen, ohne etwas zu schicken. */
        private const val PATIENCE = 1_800_000
        private const val TEAM = "-team"
        private const val JSON = "application/json; charset=utf-8"
        private const val CHAT = "/v1/chat/completions"
        private const val RESPONSES = "/v1/responses"
        private const val MESSAGES = "/v1/messages"
        private const val IMAGES = "/v1/images/generations"
        private val SHAPES = mapOf("quadrat" to Shape.SQUARE, "hoch" to Shape.PORTRAIT, "quer" to Shape.LANDSCAPE)
        private const val NOTHING = "In Bündel läuft gerade kein Modell. Starte dort zuerst eins."
        private val ORDER_ROLES = setOf("system", "developer")
        private val ENGINE_PATHS = setOf(CHAT, "/v1/completions", RESPONSES, MESSAGES, "/v1/messages/count_tokens")
        /** Manche Programme hängen /v1 selbst an, andere erwarten es in der Adresse. Hier kommt beides an. */
        fun address(path: String): String? {
            val bare = path.trimEnd('/').removePrefix("/v1").removePrefix("/v1")
            return when {
                bare == "/mcp" -> "/mcp"
                path.startsWith("/v1/") || bare == "/models" || "/v1$bare" == IMAGES || "/v1$bare" in ENGINE_PATHS -> "/v1$bare"
                else -> null
            }
        }

        private val MCP_VERSIONS = listOf("2024-11-05", "2025-03-26", "2025-06-18")

        /**
         * Passt an, woran kleine Modelle sonst scheitern: Viele erlauben Anweisungen nur ganz am Anfang, und ohne Grenze
         * schreiben sie manchmal endlos. Lange nachgedacht wird nur, wenn das Programm es ausdrücklich verlangt.
         */
        fun prepare(path: String, body: JsonObject, context: Int): JsonObject {
            val fields = body.toMutableMap()
            val list = if (path == RESPONSES) "input" else "messages"
            val (orders, talk) = (body[list] as? JsonArray).orEmpty().partition { (it as? JsonObject)?.text("role") in ORDER_ROLES }
            val orderText = orders.joinToString("\n\n") { plainText(it.jsonObject["content"]) }
            when (path) {
                CHAT -> if (orders.isNotEmpty()) {
                    fields[list] = JsonArray(listOf(buildJsonObject { put("role", "system"); put("content", orderText) }) + talk)
                }
                RESPONSES, MESSAGES -> if (orders.isNotEmpty()) {
                    val place = if (path == RESPONSES) "instructions" else "system"
                    fields[list] = JsonArray(talk)
                    fields[place] = JsonPrimitive(listOf(plainText(body[place]), orderText).filter { it.isNotBlank() }.joinToString("\n\n"))
                }
            }
            val limits = when (path) {
                CHAT -> listOf("max_tokens", "max_completion_tokens")
                RESPONSES -> listOf("max_output_tokens")
                else -> listOf("max_tokens")
            }
            if (limits.none { (fields[it] ?: JsonNull) != JsonNull }) fields[limits[0]] = JsonPrimitive(minOf(8192, context / 4))
            val effort = body.text("reasoning_effort").ifEmpty { (body["reasoning"] as? JsonObject)?.text("effort").orEmpty() }
            if (effort.isNotEmpty() && "chat_template_kwargs" !in fields) {
                val much = effort in setOf("high", "xhigh", "max")
                fields["chat_template_kwargs"] = buildJsonObject {
                    put("enable_thinking", much)
                    put("reasoning_effort", if (much) "high" else if (effort == "medium") "medium" else "low")
                }
            }
            return JsonObject(fields)
        }

        private fun JsonObject.text(name: String): String = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
        private fun JsonObject.flag(name: String): Boolean = (get(name) as? JsonPrimitive)?.booleanOrNull == true

        private fun plainText(content: JsonElement?): String = when (content) {
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.mapNotNull { (it as? JsonObject)?.text("text") }.joinToString("\n")
            else -> ""
        }

        private val TOOLS = """{"tools":[
            {"name":"buendel_fragen","title":"Bündel fragen",
             "description":"Stellt dem lokalen Sprachmodell eine Frage oder Aufgabe und gibt seine Antwort zurück. Läuft ein Team, arbeitet der Leiter eine größere Idee aus und verteilt sie auf die Geräte. Geeignet für Texte, Erklärungen, Zusammenfassungen, Übersetzungen und kleinere Code-Aufgaben. Nichts davon verlässt die Geräte des Nutzers. Das Modell sieht weder Dateien noch frühere Fragen. Eine Antwort kann einige Minuten dauern.",
             "inputSchema":{"type":"object","properties":{
               "frage":{"type":"string","description":"Die Frage oder Aufgabe, vollständig formuliert"},
               "kontext":{"type":"string","description":"Text oder Code, auf den sich die Frage bezieht"},
               "gruendlich":{"type":"boolean","description":"Vor der Antwort länger nachdenken. Besser bei kniffligen Aufgaben, dauert aber deutlich länger"}},"required":["frage"]},
             "annotations":{"readOnlyHint":true,"openWorldHint":false}},
            {"name":"buendel_bild","title":"Bild rechnen",
             "description":"Rechnet auf den Geräten des Nutzers ein neues Bild nach einer Beschreibung und gibt es zurück, zusammen mit dem Pfad der PNG-Datei. Geeignet für Illustrationen, Fotos, Hintergründe, Texturen und Entwürfe für Symbole. Der Hintergrund ist nie durchsichtig. Dauert auf einem Handy mehrere Minuten, auf einem PC mit Grafikkarte etwa eine. Ein großes Sprachmodell macht so lange Pause.",
             "inputSchema":{"type":"object","properties":{
               "beschreibung":{"type":"string","description":"Was zu sehen sein soll: Motiv, Umgebung, Licht, Stil. Je genauer, desto besser. Soll Text im Bild stehen, setze ihn in Anführungszeichen"},
               "format":{"type":"string","enum":["quadrat","hoch","quer"],"description":"quadrat ist 1024x1024, hoch 832x1216, quer 1216x832. Ein Handy rechnet halb so breit und hoch. Ohne Angabe quadrat"}},"required":["beschreibung"]},
             "annotations":{"readOnlyHint":false,"destructiveHint":false,"openWorldHint":false}},
            {"name":"buendel_status","title":"Bündel-Status","description":"Zeigt, welche Geräte verbunden sind und welches Modell läuft.",
             "inputSchema":{"type":"object","properties":{}},"annotations":{"readOnlyHint":true,"openWorldHint":false}},
            {"name":"buendel_modelle","title":"Bündel-Modelle","description":"Listet alle Modelle mit Kennung auf und sagt, welche geladen sind und auf die Geräte passen.",
             "inputSchema":{"type":"object","properties":{}},"annotations":{"readOnlyHint":true,"openWorldHint":false}},
            {"name":"buendel_starten","title":"Modell starten","description":"Startet ein geladenes Modell und wartet, bis es bereit ist. Ein anderes, das gerade läuft, wird dafür beendet.",
             "inputSchema":{"type":"object","properties":{"modell":{"type":"string","description":"Kennung aus buendel_modelle, zum Beispiel qwen3.5-9b"}},"required":["modell"]},
             "annotations":{"readOnlyHint":false,"destructiveHint":false,"openWorldHint":false}},
            {"name":"buendel_beenden","title":"Modell beenden","description":"Beendet das laufende Modell und gibt den Arbeitsspeicher frei.",
             "inputSchema":{"type":"object","properties":{}},"annotations":{"readOnlyHint":false,"destructiveHint":false,"openWorldHint":false}}]}"""
    }
}
