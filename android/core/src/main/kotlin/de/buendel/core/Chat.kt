package de.buendel.core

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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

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
        val history = trim(request.messages.filter { it.role == "user" || it.role == "assistant" }, (context - 3000) * 3)
        // Programme bringen eigene Anweisungen mit.
        val orders = request.messages.filter { it.role == "system" || it.role == "developer" }.joinToString("\n\n") { it.content }.ifBlank { SYSTEM }
        val team = session.info.members.filter { it.phase == Phase.READY }
        emit(ChatEvent("members", members = team))
        val messages = if (session.info.mode == Mode.TEAM && team.size > 1) {
            val drafts = collect(chief, team, orders, trim(history), request.think, emit)
            if (drafts.size > 1) merged(orders, history, drafts) else listOf(Message("system", orders)) + history
        } else {
            listOf(Message("system", orders)) + history
        }
        val stats = local(chief, body(messages, request.think, minOf(4096, context / 4), 0.6)).use { stream(it.inputStream, emit) }
        emit(ChatEvent("done", tokens = stats.tokens, perSecond = stats.perSecond))
    }

    /** Alle Handys schreiben gleichzeitig einen Entwurf. Wer zu lange braucht oder ausfällt, wird übergangen. */
    private fun collect(
        chief: Endpoint, team: List<Member>, orders: String, history: List<Message>, think: Boolean, emit: (ChatEvent) -> Unit,
    ): List<String> {
        val drafts = ConcurrentHashMap<Int, String>()
        val open = ConcurrentHashMap<Int, AutoCloseable>()
        val began = System.nanoTime()
        val threads = team.mapIndexed { i, member ->
            background("draft-${member.name}") {
                val text = StringBuilder()
                try {
                    val role = ROLES[i % ROLES.size]
                    val body = body(listOf(Message("system", "$orders $role")) + history, think, 700, 0.6 + 0.1 * (i % 3))
                    val source: Pair<InputStream, AutoCloseable> = if (member.id == node.id) {
                        local(chief, body).let { it.inputStream to it }
                    } else {
                        val peer = node.peers().first { it.id == member.id }
                        val response = node.open(peer, "POST", "/peer/complete", body, readMs = ANSWER_TIMEOUT)
                        if (response.status != 200) response.use { throw IOException(errorText(it.text())) }
                        response.body to response
                    }
                    open[i] = source.second
                    source.second.use {
                        stream(source.first) {
                            if (it.type == "text") {
                                text.append(it.text)
                                emit(ChatEvent("draft", it.text, member.id))
                            }
                        }
                    }
                    if (text.isNotBlank()) drafts[i] = text.toString()
                    runCatching { emit(ChatEvent("draft-done", member = member.id)) }
                } catch (e: Exception) {
                    node.log("Entwurf von ${member.name} fehlt: ${e.message}")
                    runCatching { emit(ChatEvent("draft-done", member = member.id, text = "ausgefallen")) }
                }
            }
        }
        // Höchstens dreimal so lange warten wie auf das schnellste Handy.
        var limit = TimeUnit.MILLISECONDS.toNanos(ANSWER_TIMEOUT.toLong())
        var first = true
        while (threads.any { it.isAlive } && System.nanoTime() - began < limit) {
            Thread.sleep(50)
            if (first && drafts.isNotEmpty()) {
                first = false
                limit = maxOf((System.nanoTime() - began) * 3, 20_000_000_000)
            }
        }
        open.forEach { (i, connection) -> if (threads[i].isAlive) runCatching { connection.close() } }
        return drafts.toSortedMap().values.toList()
    }

    private fun merged(orders: String, history: List<Message>, drafts: List<String>): List<Message> {
        val room = 12_000 / drafts.size
        val text = buildString {
            append(history.last().content).append("\n\n---\n")
            drafts.forEachIndexed { i, draft -> append("Entwurf ").append(i + 1).append(":\n").append(draft.take(room)).append("\n\n") }
            append("---\nSchreibe jetzt die endgültige Antwort.")
        }
        return listOf(Message("system", "$orders $MERGE")) + trim(history.dropLast(1), 4_000) + Message("user", text)
    }

    /** Ältere Nachrichten fallen weg, bevor das Gedächtnis des Modells überläuft. */
    private fun trim(messages: List<Message>, limit: Int = 15_000): List<Message> {
        var room = limit
        val kept = messages.takeLastWhile { room -= it.content.length; room >= 0 }
        return kept.dropWhile { it.role != "user" }.ifEmpty { messages.takeLast(1).map { it.copy(content = it.content.takeLast(limit)) } }
    }

    private fun body(messages: List<Message>, think: Boolean, limit: Int, temperature: Double) = buildJsonObject {
        putJsonArray("messages") {
            messages.forEach { add(buildJsonObject { put("role", it.role); put("content", it.content) }) }
        }
        put("stream", true)
        put("max_tokens", if (think) limit * 2 else limit)
        put("temperature", temperature)
        putJsonObject("chat_template_kwargs") {
            put("enable_thinking", think)
            put("reasoning_effort", if (think) "high" else "low")
        }
    }.toString()

    class Connection(private val http: HttpURLConnection) : AutoCloseable {
        val inputStream: InputStream = http.inputStream
        override fun close() = http.disconnect()
    }

    fun local(endpoint: Endpoint, body: String): Connection {
        val http = URL("http://127.0.0.1:${endpoint.port}/v1/chat/completions").openConnection() as HttpURLConnection
        http.connectTimeout = 3000
        http.readTimeout = ANSWER_TIMEOUT
        http.doOutput = true
        http.setRequestProperty("Content-Type", "application/json")
        http.setRequestProperty("Authorization", "Bearer ${endpoint.apiKey}")
        http.outputStream.use { it.write(body.toByteArray()) }
        if (http.responseCode != 200) {
            throw IOException(errorText(http.errorStream?.bufferedReader()?.readText() ?: "Fehler ${http.responseCode}"))
        }
        return Connection(http)
    }

    private class Stats(val tokens: Int?, val perSecond: Double?)

    /** Liest den Antwortstrom von llama.cpp und reicht jedes Stück weiter. */
    private fun stream(input: InputStream, emit: (ChatEvent) -> Unit): Stats {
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

    private fun errorText(raw: String): String = runCatching {
        val error = json.parseToJsonElement(raw).jsonObject.getValue("error")
        (error as? JsonObject)?.get("message")?.jsonPrimitive?.content ?: error.jsonPrimitive.content
    }.getOrDefault(raw.take(300))

    private companion object {
        const val ANSWER_TIMEOUT = 600_000
        const val SYSTEM = "Du bist Bündel, ein hilfreicher Assistent. Du läufst ohne Cloud auf den Geräten des Nutzers. " +
            "Antworte in der Sprache der Frage, klar und ohne Umschweife. Schreibe Formeln als normalen Text, nie als LaTeX."
        const val MERGE = "Zu der Frage liegen mehrere unabhängige Entwürfe vor. Vergleiche sie, behalte das Richtige, " +
            "verbessere Fehler und Widersprüche und schreibe eine einzige gute Antwort. Erwähne die Entwürfe nicht."
        val ROLES = listOf(
            "Beantworte die Frage direkt und vollständig.",
            "Prüfe jeden Schritt und rechne nach, bevor du dich festlegst.",
            "Achte besonders auf Ausnahmen, Nachteile und Einzelheiten, die leicht übersehen werden.",
            "Erkläre vom Einfachen zum Schwierigen und nenne ein konkretes Beispiel.",
        )
    }
}
