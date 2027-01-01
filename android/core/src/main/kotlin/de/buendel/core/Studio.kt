package de.buendel.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/** Die Form eines Bildes. Alle haben etwa gleich viele Bildpunkte und dauern gleich lang. */
@Serializable
enum class Shape(val width: Int, val height: Int) {
    SQUARE(1024, 1024),
    PORTRAIT(832, 1216),
    LANDSCAPE(1216, 832);

    companion object {
        /** Die Form, die einer Größe wie „1536x1024" am nächsten kommt. */
        fun like(size: String): Shape {
            val (width, height) = size.lowercase().split('x').mapNotNull { it.trim().toDoubleOrNull() }.takeIf { it.size == 2 && it.min() > 0 } ?: return SQUARE
            return if (width / height > 1.15) LANDSCAPE else if (height / width > 1.15) PORTRAIT else SQUARE
        }
    }
}

@Serializable
data class PaintRequest(
    val prompt: String,
    val shape: Shape = Shape.SQUARE,
    /** Ein Bild in Base64, nach dem sich das neue richtet. */
    val sample: String? = null,
)

/** Was beim Rechnen eines Bildes fließt, zur Oberfläche und zwischen den Geräten. */
@Serializable
data class PaintEvent(
    /** step, picture oder error */
    val type: String,
    val text: String? = null,
    /** 0 bis 1, solange ein Fortschritt bekannt ist. */
    val progress: Double? = null,
    /** Unter diesem Namen liegt das fertige Bild auf dem Gerät, das gefragt wurde. */
    val picture: String? = null,
    /** Das Bild selbst, nur zwischen den Geräten. */
    val data: String? = null,
    val device: String? = null,
    val seconds: Int? = null,
    /** So hat der Teamleiter die Idee ausgearbeitet. */
    val prompt: String? = null,
)

/** Was ein Gerät den anderen über seine Bilder erzählt. */
@Serializable
data class StudioInfo(
    val installed: Boolean,
    /** Rechnet gerade ein Bild und ist so lange für nichts anderes frei. */
    val busy: Boolean = false,
    val partial: Long = 0,
    val download: DownloadInfo? = null,
)

/** Ein Gerät im Bündel, das Bilder rechnen kann. */
@Serializable
data class StudioPlace(val id: String, val device: String, val kind: String, val here: Boolean, val info: StudioInfo)

/** Was die Oberfläche über Bilder zeigt. */
@Serializable
data class StudioView(
    val name: String,
    val maker: String,
    val note: String,
    val bytes: Long,
    /** Alle, die es können. Das erste rechnet. */
    val places: List<StudioPlace> = emptyList(),
)

/** Auf welches Gerät das Bildmodell soll. */
@Serializable
internal data class StudioTarget(val device: String)

@Serializable
internal data class PauseRequest(val session: String)

@Serializable
internal data class PauseAnswer(val paused: Boolean)

/** Rechnet Bilder: auf einem Handy, das stark genug ist, sonst auf einem PC. */
internal class Studio(private val node: Node, private val folder: File) {
    private val model = Catalog.pictures
    private val able = node.platform.paintBinary != null

    /** Ein Handy hat keine Grafikkarte, die mitrechnet. Damit es in Minuten fertig wird, malt es kleiner und in weniger Schritten. */
    private val small = node.platform.kind == "phone"
    private val turn = ReentrantLock(true)
    private val open = AtomicInteger()

    @Volatile var busy = false
        private set

    /** Wahr, solange hier jemand auf ein Bild wartet, egal wer es rechnet. */
    val working: Boolean get() = open.get() > 0

    // ---- Auskunft ----

    fun info(): StudioInfo? = if (!able) null else StudioInfo(installed(), busy, partial(), download())

    fun view() = StudioView(model.name, model.maker, model.note, model.bytes, places().map { it.view })

    /** [peer] ist null, wenn es dieses Gerät selbst ist. */
    private class Place(val view: StudioPlace, val peer: Peer?)

    /** Wer das Bildmodell schon hat, geht vor. Dann kommen die Handys, denn ein PC leitet nur und springt ein, wenn keins kann. */
    private fun places(): List<Place> {
        val here = info()?.let { Place(StudioPlace(node.id, node.name, node.platform.kind, true, it), null) }
        val others = node.peers().filter { it.online }.mapNotNull { peer ->
            val info = peer.info ?: return@mapNotNull null
            info.studio?.let { Place(StudioPlace(peer.id, peer.name, info.kind, false, it), peer) }
        }
        return (listOfNotNull(here) + others).sortedWith(
            compareBy({ !it.view.info.installed }, { it.view.kind == "pc" }, { it.view.info.busy }, { !it.view.here }, { -(it.peer?.info?.card?.room ?: 0) }),
        )
    }

    // ---- Das Bildmodell ----

    private fun installed() = model.parts.all(node.store::has)
    private fun partial() = if (installed()) 0 else model.parts.sumOf { if (node.store.has(it)) it.bytes else node.store.partial(it) }

    /** Drei Dateien, für die Oberfläche ein Download. */
    private fun download(): DownloadInfo? {
        val loads = model.parts.mapNotNull { node.store.download(it) }
        if (loads.isEmpty()) return null
        val failed = loads.firstOrNull { it.phase == "failed" }
        val running = loads.filter { it.phase == "loading" }
        val done = model.parts.sumOf { part ->
            loads.firstOrNull { it.modelId == part.id }?.let { if (it.phase == "checking") part.bytes else it.done } ?: if (node.store.has(part)) part.bytes else node.store.partial(part)
        }
        return DownloadInfo(
            model.id, done, model.bytes, running.sumOf { it.perSecond },
            phase = if (failed != null) "failed" else if (running.isEmpty()) "checking" else "loading",
            from = running.firstOrNull()?.from.orEmpty(), error = failed?.error,
        )
    }

    /** Lädt das Bildmodell auf das Gerät mit der Kennung [device]. */
    fun load(device: String) {
        if (device == node.id) load() else tell(device, "load")
    }

    fun pause(device: String) {
        if (device == node.id) pause() else tell(device, "pause")
    }

    private fun tell(device: String, action: String) {
        val peer = node.peers().firstOrNull { it.id == device && it.online } ?: throw HttpError(409, "Dieses Gerät ist gerade nicht verbunden.")
        node.call(peer, "POST", "/peer/studio/$action")
    }

    fun load() {
        if (!able) throw HttpError(409, NOBODY)
        val missing = model.parts.filterNot(node.store::has)
        val need = missing.sumOf { it.bytes - node.store.partial(it) } + (500L shl 20)
        if (node.store.freeDisk() < need) throw HttpError(507, "Zu wenig Speicherplatz auf ${node.name}. ${gigabytes(need)} müssen frei sein.")
        missing.forEach { part -> node.store.start(part) { node.sources(part) } }
    }

    fun pause() {
        model.parts.forEach { node.store.cancel(it.id) }
    }

    fun delete() {
        if (busy) throw HttpError(409, "Es wird gerade ein Bild gerechnet. Warte, bis es fertig ist.")
        model.parts.forEach(node.store::delete)
    }

    // ---- Fertige Bilder ----

    fun picture(id: String): File? = File(folder, "$id.png").takeIf { ID.matches(id) && it.isFile }

    fun forget(id: String) {
        picture(id)?.delete()
    }

    /** Legt eine Vorlage ab. Die Oberfläche hat sie schon verkleinert. */
    fun add(data: String): String {
        val bytes = decode(data)
        size(bytes)
        return keep(bytes, false).name.removeSuffix(".png")
    }

    fun sample(id: String): String =
        Base64.getEncoder().encodeToString((picture(id) ?: throw HttpError(404, "Die Vorlage gibt es nicht mehr.")).readBytes())

    private fun keep(data: ByteArray, program: Boolean): File {
        folder.mkdirs()
        val file = File(folder, (if (program) PROGRAM else "") + randomToken(8) + ".png")
        file.writeBytes(data)
        return file
    }

    /** Bilder für andere Programme gehören zu keinem Gespräch, mit dem sie verschwinden würden. */
    fun tidy() {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(KEEP_DAYS)
        folder.listFiles()?.filter { it.name.startsWith(PROGRAM) && it.lastModified() < old }?.forEach { it.delete() }
    }

    // ---- Rechnen ----

    /** Lässt ein Bild rechnen und legt es hier ab. Wirft [tell] einen Fehler, bricht alles ab. */
    fun paint(order: PaintRequest, program: Boolean = false, attach: (AutoCloseable) -> Unit = {}, tell: (PaintEvent) -> Unit): PaintEvent {
        check(order)
        open.incrementAndGet()
        try {
            val place = places().firstOrNull() ?: node.refreshPeers().let { places().firstOrNull() } ?: throw HttpError(409, NOBODY)
            // Andere Programme beschreiben schon genau, was sie wollen. Und eine Vorlage sieht der Teamleiter nicht.
            val worked = if (program || order.sample != null || !place.view.info.installed) null else work(order.prompt, tell)
            val job = if (worked == null) order else order.copy(prompt = worked)
            val done = if (place.peer == null) draw(job, tell) else ask(place.peer, job, attach, tell)
            val file = keep(Base64.getDecoder().decode(done.data), program)
            return done.copy(data = null, picture = file.name.removeSuffix(".png"), prompt = worked)
        } finally {
            open.decrementAndGet()
        }
    }

    /** Der Teamleiter arbeitet die Idee aus. Läuft kein Team oder klappt es nicht, bleibt sie, wie sie ist. */
    private fun work(idea: String, tell: (PaintEvent) -> Unit): String? {
        val now = node.currentSession()?.takeIf { it.mode == Mode.TEAM && it.phase == Phase.READY } ?: return null
        val leader = now.members.firstOrNull { it.id == now.chief }?.name ?: return null
        tell(PaintEvent("step", "$leader arbeitet deine Idee aus", device = leader))
        return node.chat.depict(idea)?.take(4000)
    }

    private fun check(order: PaintRequest) {
        if (order.prompt.isBlank()) throw HttpError(400, "Beschreibe, was auf dem Bild zu sehen sein soll.")
        if (order.prompt.length > 4000) throw HttpError(400, "Die Beschreibung ist zu lang. Erlaubt sind 4000 Zeichen.")
        order.sample?.let { size(decode(it)) }
    }

    private fun ask(peer: Peer, order: PaintRequest, attach: (AutoCloseable) -> Unit, tell: (PaintEvent) -> Unit): PaintEvent {
        val body = json.encodeToString(PaintRequest.serializer(), order)
        node.open(peer, "POST", "/peer/paint", body, readMs = 60_000, attach = attach).use { answer ->
            if (answer.status != 200) throw HttpError(502, runCatching { json.decodeFromString(Failure.serializer(), answer.text()).error }.getOrDefault("${peer.name} antwortet nicht."))
            val lines = answer.body.bufferedReader()
            while (true) {
                val line = try { lines.readLine() } catch (_: IOException) { null } ?: break
                if (!line.startsWith("data: ")) continue
                val event = json.decodeFromString(PaintEvent.serializer(), line.substring(6))
                when (event.type) {
                    "picture" -> return event
                    "error" -> throw IOException(event.text)
                    else -> tell(event)
                }
            }
        }
        throw IOException("${peer.name} hat mittendrin aufgehört. Ist Bündel dort noch offen?")
    }

    /** Rechnet auf diesem Gerät, ein Bild nach dem anderen. Jede Sekunde ein [tell], daran fällt auch auf, wenn niemand mehr wartet. */
    fun draw(order: PaintRequest, tell: (PaintEvent) -> Unit): PaintEvent {
        check(order)
        if (!able) throw HttpError(409, NOBODY)
        if (!installed()) throw HttpError(409, "Auf ${node.name} fehlt noch das Bildmodell. Lade es in Bündel unter Modelle.")
        val step = { text: String, progress: Double? -> tell(PaintEvent("step", text, progress, device = node.name)) }
        while (!turn.tryLock(1, TimeUnit.SECONDS)) step("Wartet, bis das vorige Bild fertig ist", null)
        try {
            busy = true
            val card = room(order, step)
            val began = System.nanoTime()
            val data = compute(order, card, step)
            return PaintEvent("picture", data = data, device = node.name, seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began).toInt())
        } finally {
            busy = false
            turn.unlock()
        }
    }

    /** Macht Platz. Ist auf der Grafikkarte genug frei, läuft das Sprachmodell einfach weiter. */
    private fun room(order: PaintRequest, step: (String, Double?) -> Unit): Card? {
        step("${if (small) "Arbeitsspeicher" else "Grafikkarte"} wird vorbereitet", null)
        val card = node.anyCard()
        // Mit Vorlage nimmt sich das Bild bis zu 6,5 GB auf der Karte. Daneben ist kein Platz.
        val beside = card != null && order.sample == null && node.cardBesideModel() >= model.card && node.platform.ramFree() > model.bytes + (1L shl 30)
        if (node.computing && !beside) {
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
            while (!node.makeRoom()) {
                if (System.nanoTime() > deadline) throw HttpError(409, "Das Sprachmodell ist dauernd beschäftigt. Beende es oder versuch es später noch einmal.")
                step("Wartet, bis die laufende Antwort fertig ist", null)
                Thread.sleep(1000)
            }
        }
        if (small) enoughRam()
        return node.anyCard()
    }

    /** Zu wenig Speicher hieße, dass Android die App mittendrin beendet. Nach einem Sprachmodell dauert es kurz, bis er frei ist. */
    private fun enoughRam() {
        repeat(20) {
            if (node.platform.ramFree() >= PHONE_RAM) return
            Thread.sleep(250)
        }
        throw HttpError(409, "Auf ${node.name} sind nur ${gigabytes(node.platform.ramFree())} Arbeitsspeicher frei, ein Bild braucht ${gigabytes(PHONE_RAM)}. Schließ andere Apps und versuch es noch einmal.")
    }

    private fun compute(order: PaintRequest, card: Card?, step: (String, Double?) -> Unit): String {
        val key = randomToken()
        val engine = EngineProcess.studio(node.platform, model, node.store::file, key, card)
        try {
            while (!engine.answers("/sdcpp/v1/capabilities", key)) {
                if (!engine.alive) throw IOException("Das Bildprogramm startet nicht. ${engine.trouble()}")
                Thread.sleep(200)
            }
            val sent = if (order.sample == null) engine.json("POST", "/sdcpp/v1/img_gen", key, body(order).toString())
            else engine.json("POST", "/sdcpp/v1/dgl/jobs", key, body(order, order.sample, card).toString())
            val job = sent["id"]!!.jsonPrimitive.content
            var told = 0L
            var shown = describe(null)
            while (true) {
                val state = engine.json("GET", "/sdcpp/v1/jobs/$job", key)
                when (state["status"]?.jsonPrimitive?.contentOrNull) {
                    "completed" -> {
                        val result = state.getValue("result").jsonObject
                        return (result["images"] ?: result.getValue("media")).jsonArray[0].jsonObject.getValue("b64_json").jsonPrimitive.content
                    }
                    "failed", "cancelled" -> throw IOException("Das Bild ist nicht gelungen. ${engine.trouble()}")
                }
                // Zwischendurch holt das Bildprogramm Gewichte nach. Der Balken bleibt dann stehen, statt zurückzuspringen.
                val now = describe(state["progress"] as? JsonObject).takeIf { (it.second ?: 0.0) >= (shown.second ?: 0.0) } ?: shown
                if (now != shown || System.nanoTime() - told > 1_000_000_000) {
                    shown = now
                    told = System.nanoTime()
                    step(now.first, now.second)
                }
                Thread.sleep(250)
            }
        } catch (e: IOException) {
            // Stürzt das Bildprogramm ab, sagt sein Protokoll mehr als die abgerissene Leitung.
            if (engine.ended(300)) throw IOException("Das Bildprogramm ist abgestürzt. ${engine.trouble()}", e)
            throw e
        } finally {
            engine.stop()
        }
    }

    internal fun width(shape: Shape) = if (small) shape.width / 2 else shape.width
    internal fun height(shape: Shape) = if (small) shape.height / 2 else shape.height
    private val steps = if (small) model.phoneSteps else model.steps

    private fun body(order: PaintRequest) = buildJsonObject {
        put("prompt", clean(order.prompt))
        put("width", width(order.shape))
        put("height", height(order.shape))
        put("seed", random.nextInt(Int.MAX_VALUE))
        // Die Beschreibung bliebe sonst in der Datei stehen, auch wenn jemand das Bild weitergibt.
        put("embed_image_metadata", false)
        put("output_format", "png")
        putJsonObject("sample_params") {
            put("sample_method", "euler")
            put("sample_steps", steps)
            putJsonObject("guidance") { put("txt_cfg", 1.0) }
        }
    }

    /**
     * Mit Vorlage. Der einfache Weg vergrößert jede Vorlage auf eine Million Bildpunkte. Das sprengt den Speicher der
     * Karte und dauert fünfmal so lange. Dieses Rezept lässt sie, wie sie ist.
     */
    private fun body(order: PaintRequest, sample: String, card: Card?): JsonObject {
        val scale = if (small) PHONE_SAMPLE else 1.0
        val (width, height) = size(Base64.getDecoder().decode(sample)).map { maxOf(1, ((it * scale).toInt() + 8) / 16) * 16 }
        fun path(spec: ModelSpec) = JsonPrimitive(node.store.file(spec).path.replace('\\', '/')).toString()
        val shape = "width = ${width(order.shape)}, height = ${height(order.shape)}"
        // Ohne die Angabe nähme das Rezept die Karte auch dann, wenn sie ausgeschaltet ist.
        val place = "family = \"flux2_klein\", backend = \"${card?.device?.lowercase() ?: "cpu"}\", params_backend = \"cpu\""
        val source = """
            # version: 0.0.0
            fn main(prompt, sample) {
                model = load_dit(${path(model.paint)}, $place)
                text = load_text_encoder(${path(model.text)}, $place)
                vae = load_vae(${path(model.pixels)}, $place)
                rng = make_rng("cuda", seed = ${random.nextInt(Int.MAX_VALUE)})
                pixels = tensor::interpolate(image::to_f32(image::decode(sample), channels = 3), size = [$width, $height], mode = "bilinear")
                reference = vae_to_dit_latents(vae, vae_encode(vae, pixels, rng = rng))
                base = tensor::zeros(latent_shape(vae, $shape))
                condition = encode_prompt(text, prompt, $shape)
                predict = predictor(model, condition, ref_latents = [reference], ref_index_mode = "increase")
                sigmas = make_sigmas(predict, latent = base, steps = $steps, scheduler = "flux2")
                start = add_noise(predict, base, tensor::randn_like(base, rng = rng), sigma = sigmas[0])
                latent = sample_steps(start, sigmas, predict, rng)
                return image::encode(vae_decode(vae, dit_to_vae_latents(vae, latent)), format = "png", metadata = "")
            }

            fn sample_steps(start, sigmas, predict, rng) {
                return sample(start, sigmas, predict = predict, method = "euler", rng = rng)
            }
        """.trimIndent()
        return buildJsonObject {
            put("source", source)
            putJsonObject("inputs") {
                putJsonObject("prompt") { put("type", "string"); put("value", clean(order.prompt)) }
                putJsonObject("sample") { put("type", "bytes"); put("value", sample) }
            }
        }
    }

    internal companion object {
        const val NOBODY = "Dieses Gerät kann keine Bilder rechnen. Das können PCs und neuere Handys mit 12 GB Arbeitsspeicher. Öffne Bündel dort und verbinde es."

        /** So viel Arbeitsspeicher muss auf einem Handy frei sein. Gemessen: 1,7 GB belegt es fest, dazu kommen die Gewichte, die gerade dran sind. */
        private const val PHONE_RAM = 3L shl 30

        /** Eine Vorlage verkleinert ein Handy noch einmal, wie das Bild selbst. */
        private const val PHONE_SAMPLE = 0.6
        private const val PROGRAM = "p-"
        const val KEEP_DAYS = 30L

        /** So breit und hoch darf eine Vorlage höchstens sein. Die Oberfläche verkleinert sie vorher. */
        private const val SIDE = 1024
        private val ID = Regex("(p-)?[0-9a-f]{16}")
        private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

        /** Spitze Klammern versteht das Bildprogramm als Verweis auf Dateien. */
        fun clean(prompt: String) = prompt.replace('<', ' ').replace('>', ' ').trim()

        fun decode(data: String): ByteArray = runCatching { Base64.getDecoder().decode(data) }.getOrNull() ?: throw HttpError(400, "Die Vorlage ist kein Bild.")

        /** Breite und Höhe aus dem Kopf einer PNG-Datei. */
        fun size(png: ByteArray): List<Int> {
            if (png.size < 24 || !png.copyOf(4).contentEquals(PNG)) throw HttpError(400, "Die Vorlage ist kein Bild.")
            val size = listOf(16, 20).map { at -> (0..3).fold(0) { sum, i -> (sum shl 8) or (png[at + i].toInt() and 255) } }
            if (size.any { it !in 1..SIDE }) throw HttpError(400, "Die Vorlage ist zu groß.")
            return size
        }

        /** Übersetzt den Stand des Bildprogramms. Das Laden und Verstehen am Anfang zählt als erstes Zehntel. */
        fun describe(progress: JsonObject?): Pair<String, Double?> {
            val done = progress?.get("completed")?.jsonPrimitive?.intOrNull ?: 0
            val total = progress?.get("total")?.jsonPrimitive?.intOrNull ?: 0
            return when (progress?.get("stage")?.jsonPrimitive?.contentOrNull) {
                "sampling" -> "Malt" to 0.1 + 0.8 * (if (total > 0) done.toDouble() / total else 0.0)
                "vae_decode", "encoding" -> "Macht das Bild fertig" to 0.9
                "preparing", "conditioning" -> "Liest die Beschreibung" to 0.05
                else -> "Lädt das Bildmodell" to null
            }
        }
    }
}
