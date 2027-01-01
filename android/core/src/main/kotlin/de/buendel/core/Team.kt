package de.buendel.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray

/** Welches Gerät im Team welches Modell nimmt. */
internal class Lineup(private val catalog: List<ModelSpec>) {

    fun fitting(info: NodeInfo): List<ModelSpec> = catalog.filter { Planner.fitsAlone(it.bytes, info.slot) }

    /**
     * Die Empfehlung. Ein Handy soll zügig schreiben und daneben noch Luft haben, darum höchstens halb voll. Ein PC
     * leitet: Er braucht ein kluges Modell, das trotzdem flott schreibt.
     */
    fun best(info: NodeInfo): ModelSpec? {
        val fits = fitting(info)
        val pc = info.kind == "pc"
        return fits.lastOrNull { it.id in (if (pc) LEADERS else HELPERS) && Planner.fitsAlone(if (pc) it.bytes * 3 / 2 else it.bytes * 2, info.slot) } ?: fits.firstOrNull()
    }

    /**
     * Was das Gerät wirklich nimmt: die Wahl des Nutzers, sonst das Passendste, das schon dort oder auf einem der anderen
     * Geräte liegt ([around]). Null, wenn erst etwas aus dem Internet geladen werden müsste. Das entscheidet der Nutzer.
     */
    fun pick(info: NodeInfo, around: Set<String> = emptySet()): ModelSpec? {
        val fits = fitting(info)
        fits.firstOrNull { it.id == info.team }?.let { return it }
        val limit = catalog.indexOf(best(info))
        fun choose(there: Collection<String>): ModelSpec? {
            val have = fits.filter { it.id in there }
            val quick = have.filter { (info.speeds[it.id] ?: SLOW) >= SLOW }.ifEmpty { have.take(1) }
            return quick.lastOrNull { catalog.indexOf(it) <= limit } ?: quick.firstOrNull()
        }
        return choose(info.models) ?: choose(around)
    }

    /** Ein PC leitet, wenn einer da ist und ein Modell dafür hat. Sonst das Gerät, das gefragt wurde: [devices] beginnt mit ihm. */
    fun leader(devices: List<NodeInfo>): NodeInfo? {
        val can = devices.filter { info -> info.leads && pick(info)?.let { it.id in info.models || it.id == info.team } == true }
        return can.filter { it.kind == "pc" }.maxByOrNull { it.budget + (it.card?.room ?: 0) } ?: can.firstOrNull()
    }

    private companion object {
        /** Schreibt ein Modell auf einem Gerät weniger Token pro Sekunde, nimmt es lieber ein kleineres. */
        const val SLOW = 5.0
        val HELPERS = setOf("qwen3.5-2b", "qwen3.5-4b")
        val LEADERS = setOf("qwen3.5-9b", "gpt-oss-20b")
    }
}

/**
 * Leitet eine Antwort: arbeitet die Idee aus, verteilt die Aufgaben an die Helfer und legt ihre Ergebnisse so bereit,
 * dass das Modell des Leiters daraus die fertige Antwort schreibt.
 */
internal class Lead(
    private val node: Node, private val chief: Endpoint, private val session: SessionInfo,
    /** Falsch, wenn eine ältere Fassung fragt. Sie kennt nur Entwürfe. */
    private val modern: Boolean,
    private val emit: (ChatEvent) -> Unit,
) {
    @Serializable
    internal data class Plan(val sofort: Boolean = false, val ausarbeitung: String = "", val aufgaben: List<Task> = emptyList())

    @Serializable
    internal data class Task(val titel: String = "", val auftrag: String = "")

    @Volatile private var gone: IOException? = null
    private var told = ""
    private var toldAt = 0L

    /** Reicht ein Ereignis weiter. Hat der Fragende aufgelegt, hören alle auf. */
    private fun tell(event: ChatEvent) = try {
        emit(event)
    } catch (e: IOException) {
        gone = e
        throw e
    }

    /** Sagt, was gerade geschieht, und danach alle paar Sekunden noch einmal. So fällt auch auf, wenn niemand mehr wartet. */
    private fun step(text: String) {
        if (!modern || text == told && System.nanoTime() - toldAt < 3_000_000_000) return
        told = text
        toldAt = System.nanoTime()
        tell(ChatEvent("step", text))
    }

    /** Die Nachrichten für die fertige Antwort. Null, wenn der Leiter besser gleich selbst antwortet. */
    fun prepare(orders: String, history: List<Message>): List<Message>? {
        val ready = session.members.filter { it.phase == Phase.READY }
        // Ein PC leitet nur. Ein Handy, das leitet, hat zwischendurch nichts zu tun und packt mit an.
        val workers = if (node.platform.kind == "pc") ready.filter { it.id != node.id } else ready
        step("${node.name} arbeitet deine Idee aus")
        val plan = plan(orders, history, workers.size)
        if (plan == null) {
            if (!modern) tell(ChatEvent("members", members = ready.take(1)))
            return null
        }
        if (modern) tell(ChatEvent("plan", plan.ausarbeitung, tasks = plan.aufgaben.map { it.titel }))
        else tell(ChatEvent("members", members = workers))
        val question = history.last().content
        val results = distribute(plan, workers) { task(orders, question, plan, it) }
        step("${node.name} macht daraus das Ergebnis")
        return merged(orders, question, plan, results)
    }

    // ---- Ausarbeiten ----

    private fun plan(orders: String, history: List<Message>, workers: Int): Plan? {
        val most = (workers * 2).coerceIn(3, MOST)
        val extra = orders.takeIf { it != Chat.SYSTEM }?.let { "\n\nAnweisungen des Nutzers für das Ergebnis:\n${it.take(4000)}" }.orEmpty()
        val system = Message("system", PLAN.replace("#", "$most") + extra)
        val body = Chat.body(listOf(system) + Chat.trim(history, 12_000), false, PLAN_TOKENS, 0.4, shape(most))
        val text = StringBuilder()
        try {
            node.chat.local(chief, body).use { line ->
                node.chat.stream(line.inputStream) {
                    if (it.type == "text") text.append(it.text)
                    step(told)
                }
            }
        } catch (e: IOException) {
            if (gone != null) throw e
            node.log("Kein Plan, der Leiter antwortet selbst: ${e.message}")
            return null
        }
        return read(text.toString(), most)
    }

    // ---- Verteilen ----

    /** Wer frei ist, holt sich die nächste Aufgabe. Fällt ein Gerät aus, macht sie ein anderes. */
    private fun distribute(plan: Plan, workers: List<Member>, messages: (Int) -> List<Message>): List<String?> {
        val count = plan.aufgaben.size
        val waiting = ConcurrentLinkedDeque(plan.aufgaben.indices.toList())
        val left = AtomicInteger(count)
        val tries = AtomicIntegerArray(count)
        val results = ConcurrentHashMap<Int, String>()
        val lines = ConcurrentHashMap<String, AutoCloseable>()
        val threads = workers.map { member ->
            background("aufgabe-${member.name}") {
                var failures = 0
                while (left.get() > 0 && gone == null && failures < 2) {
                    val at = waiting.poll()
                    if (at == null) {
                        Thread.sleep(200)
                        continue
                    }
                    try {
                        results[at] = solve(member, at, messages(at), lines)
                        if (modern) tell(ChatEvent("draft-done", member = member.id, task = at))
                        left.decrementAndGet()
                    } catch (e: Exception) {
                        if (gone != null) break
                        failures++
                        node.log("Aufgabe ${at + 1} auf ${member.name} gescheitert: ${e.message}")
                        if (modern) runCatching { tell(ChatEvent("draft-done", "ausgefallen", member.id, task = at)) }
                        if (tries.incrementAndGet(at) < 3) waiting.addFirst(at) else left.decrementAndGet()
                        // So kommt ein anderes Gerät zuerst an die Aufgabe, falls dieses gerade verschwindet.
                        Thread.sleep(3000)
                    }
                }
                if (!modern) runCatching { tell(ChatEvent("draft-done", member = member.id)) }
            }
        }
        try {
            while (left.get() > 0 && threads.any { it.isAlive }) {
                gone?.let { throw it }
                step("${results.size} von $count Aufgaben sind fertig")
                // Ein Gerät, das weg ist, legt nicht auf. Ohne das hier warteten alle minutenlang auf seine Aufgabe.
                node.peers().filter { !it.online }.forEach { lost -> lines[lost.id]?.let { runCatching { it.close() } } }
                Thread.sleep(250)
            }
            gone?.let { throw it }
        } finally {
            left.set(0)
            lines.values.forEach { runCatching { it.close() } }
        }
        return plan.aufgaben.indices.map { results[it] }
    }

    private fun solve(member: Member, at: Int, messages: List<Message>, lines: MutableMap<String, AutoCloseable>): String {
        if (modern) tell(ChatEvent("task", member = member.id, task = at))
        val body = Chat.body(messages, false, TASK_TOKENS, 0.6)
        val text = StringBuilder()
        val (input, line) = if (member.id == node.id) {
            node.chat.local(chief, body).let { it.inputStream to it }
        } else {
            val peer = node.peers().firstOrNull { it.id == member.id && it.online } ?: throw IOException("nicht erreichbar")
            val answer = node.open(peer, "POST", "/peer/complete", body, readMs = Chat.ANSWER_TIMEOUT, attach = { lines[member.id] = it })
            if (answer.status != 200) answer.use { throw IOException(Chat.errorText(it.text())) }
            answer.body to answer
        }
        lines[member.id] = line
        try {
            line.use {
                node.chat.stream(input) {
                    if (it.type != "text") return@stream
                    text.append(it.text)
                    tell(ChatEvent("draft", it.text, member.id, task = at))
                }
            }
        } finally {
            lines.remove(member.id)
        }
        if (text.isBlank()) throw IOException("Es kam nichts zurück.")
        return text.toString().trim()
    }

    // ---- Zusammensetzen ----

    private fun merged(orders: String, question: String, plan: Plan, results: List<String?>): List<Message> {
        // Drei Zeichen pro Token sind für Deutsch vorsichtig gerechnet.
        val room = ((session.context - Chat.reply(session.context) - 1200) * 3 - plan.ausarbeitung.length - minOf(question.length, QUESTION)).coerceIn(4000, 60_000)
        val open = plan.aufgaben.filterIndexed { i, _ -> results[i] == null }
        val text = buildString {
            append(question.take(QUESTION)).append("\n\n---\nDeine Ausarbeitung:\n").append(plan.ausarbeitung).append("\n\n")
            results.forEachIndexed { i, result ->
                if (result != null) append("Ergebnis ").append(i + 1).append(", ").append(plan.aufgaben[i].titel).append(":\n").append(result.take(room / results.size)).append("\n\n")
            }
            if (open.isNotEmpty()) append("Noch offen, erledige es selbst:\n").append(open.joinToString("\n") { "${it.titel}: ${it.auftrag}" }).append("\n\n")
            append("---\nSchreibe jetzt das fertige Ergebnis.")
        }
        return listOf(Message("system", "$orders $MERGE"), Message("user", text))
    }

    internal companion object {
        /** Mehr Aufgaben bringen nichts, der Leiter muss am Ende alle Ergebnisse lesen. */
        private const val MOST = 6
        private const val PLAN_TOKENS = 1800
        private const val TASK_TOKENS = 1200
        private const val QUESTION = 9000

        private const val PLAN = "Du leitest ein Team. Der Nutzer gibt dir eine Idee oder Frage. Du arbeitest sie aus und verteilst die Arbeit an deine Helfer. " +
            "Deine Helfer sind kleine Sprachmodelle auf Handys. Sie arbeiten gleichzeitig, sehen einander nicht und können nur Text schreiben.\n\n" +
            "Antworte als JSON:\n" +
            "sofort: true bei einem Gruß, einer kurzen Frage, einer Rechnung oder allem, was du in wenigen Sätzen selbst beantwortest. Dann bleiben ausarbeitung und aufgaben leer.\n" +
            "ausarbeitung: Was der Nutzer will, in drei bis sechs Sätzen genau ausgearbeitet: Ziel, für wen, Umfang, Stil und alle Festlegungen, an die sich jeder halten muss, zum Beispiel Namen, Zahlen und Reihenfolge. Triff sinnvolle Entscheidungen, wo der Nutzer nichts sagt. Der Nutzer liest das, also schreibe nur über das Ergebnis und nicht über Helfer, Team oder Aufgaben.\n" +
            "aufgaben: zwei bis # Aufgaben, die zusammen das ganze Ergebnis ergeben, bei einer größeren Idee eher # als zwei. Decke alles ab, woran jemand mit Erfahrung denken würde. Keine überschneidet sich mit einer anderen, und keine braucht das Ergebnis einer anderen. " +
            "titel sagt in wenigen Wörtern, worum es geht. auftrag beschreibt in zwei bis vier Sätzen, was genau zu schreiben ist, wie lang und was unbedingt vorkommen muss.\n\n" +
            "Schreibe in der Sprache des Nutzers. Zusammenfassen und Prüfen sind keine Aufgaben, das machst du am Ende selbst."

        private const val WORK = "Du gehörst zu einem Team und erledigst genau eine Aufgabe. Um den Rest kümmern sich andere. " +
            "Halte dich an die Festlegungen und liefere nur das Ergebnis deiner Aufgabe, ohne Einleitung, ohne Rückfragen und ohne Schlusswort."

        private const val MERGE = "Du leitest ein Team, und die Teile sind fertig. Setze sie zu einem vollständigen Ergebnis zusammen, das der Nutzer so verwenden kann. " +
            "Kürze nicht: Alles Brauchbare aus den Teilen kommt mit allen Einzelheiten hinein. Gliedere mit Überschriften, wenn es lang ist. Berichtige Fehler und Widersprüche, streiche Doppeltes, ergänze Fehlendes und sorge für gleiche Namen und gleichen Stil. " +
            "Erwähne weder Team noch Teile, Aufgaben oder die Ausarbeitung."

        /** Das Auftragsblatt für einen Helfer. */
        fun task(orders: String, question: String, plan: Plan, at: Int): List<Message> {
            val mine = plan.aufgaben[at]
            val others = plan.aufgaben.filterIndexed { i, _ -> i != at }.joinToString("; ") { it.titel }
            return listOf(
                Message("system", "$orders $WORK"),
                Message(
                    "user",
                    "Der Nutzer schreibt:\n${question.take(QUESTION)}\n\nSo ist es ausgearbeitet:\n${plan.ausarbeitung}\n\n" +
                        "Das übernehmen andere: $others\n\nDeine Aufgabe: ${mine.titel}\n${mine.auftrag}",
                ),
            )
        }

        /** Liest den Plan. Null heißt: Der Leiter antwortet gleich selbst. */
        fun read(text: String, most: Int): Plan? {
            val plan = runCatching {
                json.decodeFromString(Plan.serializer(), text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
            }.getOrNull() ?: return null
            val tasks = plan.aufgaben
                .map { Task(it.titel.trim().ifEmpty { it.auftrag.trim().take(60) }, it.auftrag.trim()) }
                .filter { it.auftrag.isNotEmpty() }.distinctBy { it.auftrag }.take(most)
            // Eine einzige Aufgabe ist keine Aufteilung. Das kann der Leiter selbst besser.
            return if (plan.sofort || tasks.size < 2) null else plan.copy(ausarbeitung = plan.ausarbeitung.trim(), aufgaben = tasks)
        }

        /** Die Form, an die sich der Leiter halten muss. llama.cpp lässt nichts anderes zu. */
        private fun shape(most: Int): JsonObject = buildJsonObject {
            put("type", "json_schema")
            putJsonObject("json_schema") {
                put("name", "plan")
                put("strict", true)
                putJsonObject("schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("sofort") { put("type", "boolean") }
                        putJsonObject("ausarbeitung") { put("type", "string") }
                        putJsonObject("aufgaben") {
                            put("type", "array")
                            put("maxItems", most)
                            putJsonObject("items") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("titel") { put("type", "string") }
                                    putJsonObject("auftrag") { put("type", "string") }
                                }
                                putJsonArray("required") { add("titel"); add("auftrag") }
                                put("additionalProperties", false)
                            }
                        }
                    }
                    putJsonArray("required") { add("sofort"); add("ausarbeitung"); add("aufgaben") }
                    put("additionalProperties", false)
                }
            }
        }
    }
}
