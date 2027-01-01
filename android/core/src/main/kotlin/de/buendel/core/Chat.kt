package de.buendel.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Beantwortet Fragen mit dem laufenden Bündel. */
internal class Chat(private val node: Node) {

    fun ask(request: AskRequest, emit: (ChatEvent) -> Unit) {
        val session = node.session
        if (session != null) return answer(session, request, emit)
        val chief = readyChief() ?: node.refreshPeers().let { readyChief() }
            ?: throw HttpError(409, "Es läuft gerade kein Modell. Starte zuerst eins.")
        val body = json.encodeToString(AskRequest.serializer(), request)
        node.open(chief, "POST", "/peer/ask", body, readMs = ANSWER_TIMEOUT).use { response ->
            if (response.status != 200) throw HttpError(502, errorText(response.text()))
            eachEvent(response.body) { emit(json.decodeFromString(ChatEvent.serializer(), it)) }
        }
    }

    internal fun readyChief() = node.peers().firstOrNull { it.online && it.info?.session?.phase == Phase.READY }

    private fun answer(session: Session, request: AskRequest, emit: (ChatEvent) -> Unit) {
        node.answering.incrementAndGet()
        try {
            write(session, request, emit)
        } finally {
            node.answering.decrementAndGet()
        }
    }

    private fun write(session: Session, request: AskRequest, emit: (ChatEvent) -> Unit) {
        val engine = session.engine
        if (session.info.phase != Phase.READY || engine == null) throw HttpError(409, "Das Bündel ist noch nicht bereit.")
        if (request.messages.none { it.role == "user" }) throw HttpError(400, "Die Frage fehlt.")
        val chief = Endpoint(engine.port, session.apiKey)
        val context = session.info.context
        val history = trim(request.messages.filter { it.role == "user" || it.role == "assistant" }, (context - reply(context) - 1000) * 3)
        // Programme bringen eigene Anweisungen mit.
        val orders = request.messages.filter { it.role == "system" || it.role == "developer" }.joinToString("\n\n") { it.content }.ifBlank { SYSTEM }
        val now = session.info
        val led = now.mode == Mode.TEAM && now.members.count { it.phase == Phase.READY } > 1
        if (!led) emit(ChatEvent("members", members = now.members.filter { it.phase == Phase.READY }))
        val prepared = if (led) Lead(node, chief, now, request.modern, emit).prepare(orders, history) else null
        val messages = prepared ?: (listOf(Message("system", orders)) + history)
        val stats = local(chief, body(messages, request.think, reply(context), 0.6)).use { stream(it.inputStream, emit) }
        emit(ChatEvent("done", tokens = stats.tokens, perSecond = stats.perSecond))
    }

    /** Arbeitet eine Idee zu einer Bildbeschreibung aus. Null, wenn gerade kein Team läuft oder es nicht klappt. */
    fun depict(idea: String): String? = try {
        val session = node.session
        if (session != null) {
            val engine = session.engine
            if (session.info.mode != Mode.TEAM || session.info.phase != Phase.READY || engine == null) null
            else Endpoint(engine.port, session.apiKey).let { chief ->
                node.answering.incrementAndGet()
                try {
                    val text = StringBuilder()
                    val messages = listOf(Message("system", DEPICT), Message("user", idea))
                    local(chief, body(messages, false, 400, 0.6), DEPICT_TIMEOUT).use { line -> stream(line.inputStream) { if (it.type == "text") text.append(it.text) } }
                    text.toString().trim().ifEmpty { null }
                } finally {
                    node.answering.decrementAndGet()
                }
            }
        } else {
            readyChief()?.takeIf { it.info?.leads == true && it.info?.session?.mode == Mode.TEAM }?.let { chief ->
                val body = json.encodeToString(DepictRequest.serializer(), DepictRequest(idea))
                json.decodeFromString(DepictAnswer.serializer(), node.call(chief, "POST", "/peer/depict", body, DEPICT_TIMEOUT)).text
            }
        }
    } catch (e: IOException) {
        node.log("Die Bildidee bleibt, wie sie ist: ${e.message}")
        null
    }

    class Connection(private val http: HttpURLConnection) : AutoCloseable {
        val inputStream: InputStream = http.inputStream
        override fun close() = http.disconnect()
    }

    fun local(endpoint: Endpoint, body: String, readMs: Int = ANSWER_TIMEOUT): Connection {
        val http = URL("http://127.0.0.1:${endpoint.port}/v1/chat/completions").openConnection() as HttpURLConnection
        http.connectTimeout = 3000
        http.readTimeout = readMs
        http.doOutput = true
        http.setRequestProperty("Content-Type", "application/json")
        http.setRequestProperty("Authorization", "Bearer ${endpoint.apiKey}")
        http.outputStream.use { it.write(body.toByteArray()) }
        if (http.responseCode != 200) {
            throw IOException(errorText(http.errorStream?.bufferedReader()?.readText() ?: "Fehler ${http.responseCode}"))
        }
        return Connection(http)
    }

    class Stats(val tokens: Int?, val perSecond: Double?)

    /** Liest den Antwortstrom von llama.cpp und reicht jedes Stück weiter. */
    fun stream(input: InputStream, emit: (ChatEvent) -> Unit): Stats {
        var timings: JsonObject? = null
        eachEvent(input) { data ->
            if (data == "[DONE]") return@eachEvent
            val chunk = json.parseToJsonElement(data).jsonObject
            chunk["error"]?.let { throw IOException(errorText(data)) }
            chunk["timings"]?.let { timings = it as? JsonObject }
            val delta = chunk["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta") as? JsonObject ?: return@eachEvent
            delta["reasoning_content"]?.jsonPrimitive?.contentOrNull?.let { emit(ChatEvent("thought", it)) }
            delta["content"]?.jsonPrimitive?.contentOrNull?.let { if (it.isNotEmpty()) emit(ChatEvent("text", it)) }
        }
        return Stats(timings?.get("predicted_n")?.jsonPrimitive?.intOrNull, timings?.get("predicted_per_second")?.jsonPrimitive?.doubleOrNull)
    }

    private fun eachEvent(input: InputStream, handle: (String) -> Unit) {
        input.bufferedReader().forEachLine { if (it.startsWith("data: ")) handle(it.substring(6)) }
    }

    internal companion object {
        const val ANSWER_TIMEOUT = 600_000
        private const val DEPICT_TIMEOUT = 90_000
        const val SYSTEM = "Du bist Bündel, ein hilfreicher Assistent. Du läufst ohne Cloud auf den Geräten des Nutzers. " +
            "Antworte in der Sprache der Frage, klar und ohne Umschweife. Schreibe Formeln als normalen Text, nie als LaTeX."
        private const val DEPICT = "Der Nutzer nennt dir eine Idee für ein Bild. Arbeite sie zu einer Bildbeschreibung aus, nach der ein Bildprogramm malt. " +
            "Beschreibe in zwei bis vier Sätzen, was zu sehen ist: Motiv, Umgebung, Bildausschnitt, Licht, Farben und Stil. Behalte alles, was der Nutzer festlegt, und erfinde nichts, was dem widerspricht. " +
            "Soll Text im Bild stehen, übernimm ihn wörtlich in Anführungszeichen. Antworte nur mit der Beschreibung, in der Sprache des Nutzers."

        /** So lang darf eine Antwort werden, in Token. */
        fun reply(context: Int) = minOf(4096, context / 4)

        /** Ältere Nachrichten fallen weg, bevor das Gedächtnis des Modells überläuft. */
        fun trim(messages: List<Message>, limit: Int): List<Message> {
            var room = limit
            val kept = messages.takeLastWhile { room -= it.content.length; room >= 0 }
            return kept.dropWhile { it.role != "user" }.ifEmpty { messages.takeLast(1).map { it.copy(content = it.content.takeLast(limit)) } }
        }

        fun body(messages: List<Message>, think: Boolean, limit: Int, temperature: Double, shape: JsonObject? = null) = buildJsonObject {
            putJsonArray("messages") {
                messages.forEach { add(buildJsonObject { put("role", it.role); put("content", it.content) }) }
            }
            put("stream", true)
            put("max_tokens", if (think) limit * 2 else limit)
            put("temperature", temperature)
            shape?.let { put("response_format", it) }
            putJsonObject("chat_template_kwargs") {
                put("enable_thinking", think)
                put("reasoning_effort", if (think) "high" else "low")
            }
        }.toString()

        fun errorText(raw: String): String = runCatching {
            val error = json.parseToJsonElement(raw).jsonObject.getValue("error")
            (error as? JsonObject)?.get("message")?.jsonPrimitive?.content ?: error.jsonPrimitive.content
        }.getOrDefault(raw.take(300))
    }
}

@Serializable
internal data class DepictRequest(val idea: String)

@Serializable
internal data class DepictAnswer(val text: String? = null)
