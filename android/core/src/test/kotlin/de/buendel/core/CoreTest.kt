package de.buendel.core

import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlannerTest {
    private val gb = 1_000_000_000L
    private fun layout(blocks: Int, size: Long, output: Long = 0, input: Long = 0) =
        ModelLayout(input, LongArray(blocks) { size }, output, 0)

    @Test
    fun `verteilt alle Schichten lückenlos`() {
        val slots = listOf(Slot("a", 7 * gb), Slot("b", 7 * gb), Slot("c", 4 * gb))
        val shares = assertNotNull(Planner.split(layout(40, gb / 4, output = gb / 2, input = gb / 2), slots))
        assertEquals(0, shares.first().from)
        shares.zipWithNext { a, b -> assertEquals(a.until, b.from) }
        assertEquals(40, shares.last().until)
        assertEquals(1, shares.count { it.output })
        assertEquals(41, shares.sumOf { it.units })
        assertEquals(40 * (gb / 4) + gb, shares.sumOf { it.bytes })
    }

    @Test
    fun `niemand bekommt mehr als er tragen kann`() {
        val slots = listOf(Slot("a", 3 * gb), Slot("b", 6 * gb), Slot("c", 5 * gb))
        val shares = assertNotNull(Planner.split(layout(30, gb / 3, output = gb / 3), slots))
        shares.zip(slots) { share, slot -> assertTrue(share.bytes + Planner.OVERHEAD <= slot.budget) }
    }

    @Test
    fun `das stärkere Handy trägt mehr`() {
        val shares = assertNotNull(Planner.split(layout(30, gb / 5), listOf(Slot("a", 4 * gb), Slot("b", 8 * gb))))
        assertTrue(shares[1].units > shares[0].units)
    }

    @Test
    fun `der PC wird zuerst gefüllt`() {
        val slots = listOf(Slot("handy", 7 * gb), Slot("pc", 16 * gb, fast = true), Slot("tablet", 5 * gb))
        val small = assertNotNull(Planner.split(layout(40, gb / 4), slots))
        assertEquals(listOf(0, 41, 0), small.map { it.units })
        val big = assertNotNull(Planner.split(layout(40, gb / 2), slots))
        assertTrue(big[1].bytes > 15 * gb && big[0].units > 0 && big[2].units > 0)
        assertEquals(41, big.sumOf { it.units })
    }

    @Test
    fun `auf Wunsch tragen alle gleich viel`() {
        val slots = listOf(Slot("pc", 16 * gb, fast = true), Slot("handy", 7 * gb))
        val shares = assertNotNull(Planner.split(layout(40, gb / 4), slots, even = true))
        assertTrue(shares[0].units - shares[1].units in -2..2, "$shares")
        // Ein schwaches Gerät trägt, so viel es kann, den Rest nimmt der PC.
        val weak = assertNotNull(Planner.split(layout(40, gb / 4), listOf(Slot("handy", 2 * gb), Slot("pc", 16 * gb, fast = true)), even = true))
        assertTrue(weak[0].units in 3..8 && weak.sumOf { it.units } == 41, "$weak")
    }

    @Test
    fun `zu großes Modell wird abgelehnt`() {
        assertNull(Planner.split(layout(40, gb), listOf(Slot("a", 7 * gb), Slot("b", 7 * gb))))
    }

    @Test
    fun `mehr Handys machen größere Modelle möglich`() {
        val phone = 12 * gb / 100 * 60
        fun best(count: Int) = Catalog.models.indexOfLast { m -> Planner.fit(m.bytes, List(count) { Slot("$it", phone) }) != Fit.NO }
        val ladder = (1..4).map(::best)
        assertEquals(ladder.sorted(), ladder)
        assertTrue(ladder.last() > ladder.first())
        assertEquals("qwen3.5-9b", Catalog.models[ladder[0]].id)
        assertEquals("gpt-oss-20b", Catalog.models[ladder[1]].id)
    }
}

class SecureChannelTest {
    private fun pair(client: BundleKey, server: BundleKey, talk: (SecureChannel, SecureChannel) -> Unit) {
        ServerSocket(0, 1, loopback).use { listener ->
            var accepted: SecureChannel? = null
            var failure: Exception? = null
            val side = thread {
                try {
                    val socket = listener.accept()
                    assertContentEquals(SecureChannel.MAGIC, socket.getInputStream().readExactly(4))
                    accepted = SecureChannel.accept(socket, socket.getInputStream(), server).second
                } catch (e: Exception) {
                    failure = e
                }
            }
            val channel = SecureChannel.connect("127.0.0.1", listener.localPort, client, 'H', 3000)
            side.join(3000)
            failure?.let { throw it }
            talk(channel, accepted!!)
        }
    }

    @Test
    fun `überträgt große Daten unverändert`() {
        val key = BundleKey.derive("ABCDE23456")
        val data = ByteArray(500_000).also { java.util.Random(1).nextBytes(it) }
        pair(key, key) { a, b ->
            thread { a.output.write(data) }
            assertContentEquals(data, b.input.readExactly(data.size))
            thread { b.output.write(data) }
            assertContentEquals(data, a.input.readExactly(data.size))
        }
    }

    @Test
    fun `falscher Code kommt nicht herein`() {
        assertFailsWith<WrongCodeException> {
            pair(BundleKey.derive("ABCDE23456"), BundleKey.derive("ABCDE23457")) { _, _ -> }
        }
    }

    @Test
    fun `Code wird aufgeräumt gelesen`() {
        assertEquals("ABCDE23456", BundleCode.normalize(" abcde-23456 "))
        assertNull(BundleCode.normalize("ABCDE2345"))
        assertNull(BundleCode.normalize("ABCDE2345O"))
        assertEquals(BundleCode.generate().length, 10)
    }
}

class ModelStoreTest {
    private val data = ByteArray(3_000_000).also { java.util.Random(2).nextBytes(it) }
    private fun spec(sha: String) = ModelSpec("m", "M", "", "", data.size.toLong(), "", "r", "v", "m.gguf", sha)
    private val good = java.security.MessageDigest.getInstance("SHA-256").digest(data).hex()

    @Test
    fun `setzt nach einem Abriss an derselben Stelle fort und prüft die Summe`() {
        val dir = Files.createTempDirectory("store").toFile()
        val spec = spec(good)
        val store = ModelStore(dir, listOf(spec)) {}
        java.io.File(dir, "models/m.gguf.part").writeBytes(data.copyOf(1_000_000))
        val offsets = mutableListOf<Long>()
        store.start(spec) {
            listOf(Source("Test") { offset -> offsets += offset; ByteArrayInputStream(data, offset.toInt(), data.size) })
        }
        store.await(spec, { false }) {}
        assertEquals(listOf(1_000_000L), offsets)
        assertContentEquals(data, store.file(spec).readBytes())
        assertEquals(listOf("m"), store.installed())
    }

    @Test
    fun `beschädigte Datei wird verworfen`() {
        val dir = Files.createTempDirectory("store").toFile()
        val spec = spec("0".repeat(64))
        val store = ModelStore(dir, listOf(spec)) {}
        store.start(spec) { listOf(Source("Test") { ByteArrayInputStream(data) }) }
        assertFailsWith<java.io.IOException> { store.await(spec, { false }) {} }
        assertEquals(emptyList(), store.installed())
    }

    private fun folder() = Files.createTempDirectory("store").toFile()
    private fun settled(store: ModelStore) {
        store.settle()
        repeat(200) { if (store.loading()) Thread.sleep(20) }
    }

    @Test
    fun `findet Modelle nach einer Neuinstallation wieder, ohne sie neu zu laden`() {
        val outside = folder()
        java.io.File(outside, "m.gguf").writeBytes(data)
        val spec = spec(good)
        val home = folder()
        val store = ModelStore(home, listOf(spec), { outside }) {}
        assertEquals(emptyList(), store.installed(), "ungeprüft zählt es nicht")
        settled(store)
        assertEquals(listOf("m"), store.installed())
        assertContentEquals(data, store.file(spec).readBytes())
        val again = ModelStore(home, listOf(spec), { outside }) {}
        assertEquals(listOf("m"), again.installed(), "nach einem Neustart ohne neue Prüfung")
        java.io.File(outside, "m.gguf").apply { writeBytes(data.copyOf().also { it[5]++ }); setLastModified(1_000_000) }
        assertEquals(emptyList(), again.installed(), "verändert zählt es nicht mehr")
        settled(again)
        assertEquals(emptyList(), again.installed())
        assertEquals("failed", again.downloads().single().phase)
    }

    @Test
    fun `setzt auch einen halben Download aus der früheren Installation fort`() {
        val outside = folder()
        java.io.File(outside, "m.gguf.part").writeBytes(data.copyOf(2_000_000))
        val spec = spec(good)
        val store = ModelStore(folder(), listOf(spec), { outside }) {}
        assertEquals(2_000_000, store.partial(spec))
        val offsets = mutableListOf<Long>()
        store.start(spec) { listOf(Source("Test") { offsets += it; ByteArrayInputStream(data, it.toInt(), data.size) }) }
        store.await(spec, { false }) {}
        assertEquals(listOf(2_000_000L), offsets)
        assertEquals(0, store.partial(spec))
        assertTrue(java.io.File(outside, "m.gguf").exists())
    }

    @Test
    fun `legt vorhandene Modelle in den bleibenden Ordner und löscht erst nach der Prüfung`() {
        val home = folder()
        val outside = java.io.File(folder(), "Buendel")
        var allowed: java.io.File? = null
        val inside = java.io.File(home, "models/m.gguf")
        val spec = spec(good)
        val store = ModelStore(home, listOf(spec), { allowed }) {}
        inside.writeBytes(data)
        settled(store)
        assertTrue(inside.exists() && !outside.exists(), "ohne Erlaubnis bleibt alles, wo es ist")
        allowed = outside
        settled(store)
        assertTrue(inside.exists(), "das Original bleibt bis zum nächsten Durchgang")
        assertEquals(listOf("m"), store.installed())
        settled(store)
        assertTrue(!inside.exists())
        assertContentEquals(data, java.io.File(outside, "m.gguf").readBytes())
        assertEquals(listOf("m"), store.installed())
        store.delete(spec)
        assertTrue(outside.list()!!.isEmpty())
        assertEquals(emptyList(), store.installed())
    }

    @Test
    fun `eine beschädigte Kopie ersetzt nie das Original`() {
        val home = folder()
        val outside = folder()
        val spec = spec("0".repeat(64))
        val store = ModelStore(home, listOf(spec), { outside }) {}
        val inside = java.io.File(home, "models/m.gguf").apply { writeBytes(data) }
        repeat(3) { settled(store) }
        assertTrue(inside.exists())
        assertTrue(outside.list()!!.isEmpty())
    }
}

class CardTest {
    private val gb = 1_000_000_000L

    @Test
    fun `nimmt nur Karten mit eigenem Speicher`() {
        val card = assertNotNull(Card.parse("""
            0.00.067.286 D ggml_vulkan: 0 = Intel(R) UHD Graphics 770 (Intel Corporation) | uma: 1 | fp16: 1 |
            0.00.067.286 D ggml_vulkan: 1 = Radeon RX 5500 XT (AMD proprietary driver) | uma: 0 | rebar: 0 | fp16: 1 |
            Available devices:
              Vulkan0: Intel(R) UHD Graphics 770 (16000 MiB, 15000 MiB free)
              Vulkan1: Radeon RX 5500 XT (8176 MiB, 7382 MiB free)
        """.lines()))
        assertEquals("Vulkan1" to "Radeon RX 5500 XT", card.device to card.name)
        assertEquals((7382L - 1200) * 1024 * 1024, card.room)
        assertEquals(0, Card("Vulkan0", "Belegt", 2 * gb).room)
        assertNull(Card.parse(listOf("Available devices:")))
    }

    @Test
    fun `die letzten Schichten kommen auf die Karte`() {
        val layout = ModelLayout(gb, LongArray(10) { gb }, gb, 0)
        assertEquals(6, Planner.onCard(layout, Share("pc", 0, 10, true, 12 * gb), 6 * gb + 5))
        assertEquals(4, Planner.onCard(layout, Share("pc", 0, 4, false, 5 * gb), 6 * gb))
        assertEquals(0, Planner.onCard(layout, Share("pc", 0, 10, true, 12 * gb), 0))
    }

    @Test
    fun `die Karte macht größere Modelle möglich`() {
        val layout = ModelLayout(0, LongArray(20) { gb }, 0, 0)
        assertNull(Planner.split(layout, listOf(Slot("pc", 16 * gb, fast = true))))
        assertNotNull(Planner.split(layout, listOf(Slot("pc", 16 * gb, fast = true, card = 6 * gb))))
    }
}

class ProgramsTest {
    private fun prepare(path: String, body: String) =
        Programs.prepare(path, json.parseToJsonElement(body.replace('\'', '"')).jsonObject, 32768)

    private fun request(headers: Map<String, String>, body: String, length: Long = -1) =
        Request("POST", "/v1/chat/completions", headers, ByteArrayInputStream(body.toByteArray()), length, null)

    @Test
    fun `Anweisungen wandern gesammelt an den Anfang`() {
        val chat = prepare(
            "/v1/chat/completions",
            "{'messages':[{'role':'system','content':'A'},{'role':'user','content':'Hallo'},{'role':'developer','content':[{'type':'text','text':'B'}]}]}",
        )
        assertEquals("""[{"role":"system","content":"A\n\nB"},{"role":"user","content":"Hallo"}]""", chat["messages"].toString())
        val responses = prepare("/v1/responses", "{'instructions':'A','input':[{'role':'developer','content':'B'},{'role':'user','content':'Hallo'}]}")
        assertEquals("\"A\\n\\nB\"", responses["instructions"].toString())
        assertEquals("""[{"role":"user","content":"Hallo"}]""", responses["input"].toString())
        // Eine einfache Frage ohne Liste bleibt, wie sie ist.
        assertEquals("\"Hallo\"", prepare("/v1/responses", "{'input':'Hallo'}")["input"].toString())
    }

    @Test
    fun `Länge und Nachdenken nur ändern wenn das Programm nichts sagt`() {
        assertEquals("8192", prepare("/v1/chat/completions", "{'messages':[]}")["max_tokens"].toString())
        assertNull(prepare("/v1/chat/completions", "{'messages':[],'max_completion_tokens':5}")["max_tokens"])
        assertEquals("8192", prepare("/v1/responses", "{'input':'x','max_output_tokens':null}")["max_output_tokens"].toString())
        assertNull(prepare("/v1/chat/completions", "{'messages':[]}")["chat_template_kwargs"])
        assertTrue("\"enable_thinking\":true" in prepare("/v1/responses", "{'input':'x','reasoning':{'effort':'high'}}")["chat_template_kwargs"].toString())
        assertTrue("\"enable_thinking\":false" in prepare("/v1/chat/completions", "{'messages':[],'reasoning_effort':'medium'}")["chat_template_kwargs"].toString())
    }

    @Test
    fun `liest Anfragen in Stücken und beide Arten von Schlüsseln`() {
        val chunked = mapOf("transfer-encoding" to "chunked")
        assertEquals("Müller", request(chunked, "4;x=1\r\nMül\r\n3\r\nler\r\n0\r\n\r\n").text())
        assertFailsWith<HttpError> { request(chunked, "zz\r\n").text() }
        assertFailsWith<HttpError> { request(chunked, "FF\r\n").text(limit = 10) }
        assertEquals("abc", request(mapOf("authorization" to "bearer abc"), "").bearer)
        assertEquals("abc", request(mapOf("authorization" to "", "x-api-key" to "abc"), "").bearer)
        assertNull(request(emptyMap(), "").bearer)
    }

    @Test
    fun `findet die Adresse mit und ohne v1`() {
        for (path in listOf("/v1/chat/completions", "/chat/completions", "/v1/v1/chat/completions", "/v1/chat/completions/")) {
            assertEquals("/v1/chat/completions", Programs.address(path))
        }
        assertEquals("/v1/models/qwen", Programs.address("/v1/models/qwen"))
        assertEquals("/mcp", Programs.address("/mcp/"))
        assertNull(Programs.address("/"))
        assertNull(Programs.address("/assets/index.js"))
    }

    @Test
    fun `mehr freier Speicher heißt mehr Gedächtnis`() {
        val gb = 1_000_000_000L
        val spec = Catalog.models.first { it.id == "qwen3.5-9b" }
        val layout = ModelLayout(gb / 10, LongArray(32) { spec.bytes / 33 }, spec.bytes / 33, 0)
        fun plan(vararg slots: Slot) = assertNotNull(Planner.plan(spec, layout, slots.toList(), false))
        assertEquals(65536, plan(Slot("pc", 17 * gb, fast = true)).context)
        // Ist gerade wenig frei, läuft es trotzdem, nur mit kleinerem Gedächtnis.
        assertEquals(Planner.CONTEXT, plan(Slot("pc", 17 * gb, fast = true, free = 6 * gb)).context)
        // Für mehr Gedächtnis wird kein zweites Gerät dazugeholt, das alles langsamer macht.
        assertEquals(1, plan(Slot("pc", 7 * gb, fast = true), Slot("handy", 7 * gb)).shares.count { it.units > 0 })
    }
}

class UpdaterTest {
    private val dir = Files.createTempDirectory("update").toFile()
    private val apk = ByteArray(300_000) { (it * 7).toByte() }
    private val installed = java.util.concurrent.LinkedBlockingQueue<java.io.File>()
    private var newest = 5
    private var sent = apk

    private val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { call ->
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(apk).hex()
            val body = if (call.requestURI.query == "apk=1") sent else """{"code":$newest,"version":"2.$newest","size":${apk.size},"sha256":"$hash"}""".toByteArray()
            val right = call.requestHeaders.getFirst("X-Key") == "geheim"
            call.sendResponseHeaders(if (right) 200 else 403, if (right) body.size.toLong() else -1)
            if (right) call.responseBody.write(body)
            call.close()
        }
        start()
    }

    private fun updater(own: Long = 4, secret: String = "geheim") = Updater(object : Updates {
        override val code = own
        override val version = "2.$own"
        override val url = "http://127.0.0.1:${server.address.port}/"
        override val key = secret
        override fun install(file: java.io.File) { installed.put(file) }
    }, dir) {}

    private fun installing() = installed.poll(5, java.util.concurrent.TimeUnit.SECONDS)

    private fun failure(updater: Updater): String {
        repeat(100) { updater.info.error?.let { return it }; Thread.sleep(50) }
        error("Kein Fehler gemeldet")
    }

    @kotlin.test.AfterTest
    fun close() {
        server.stop(0)
        dir.deleteRecursively()
    }

    @Test
    fun `lädt eine neuere Fassung und gibt sie unverändert weiter`() {
        val updater = updater()
        updater.look()
        assertEquals("2.5", updater.info.version)
        assertEquals("idle", updater.info.phase)
        updater.start()
        assertContentEquals(apk, assertNotNull(installing()).readBytes())
        assertEquals("ready", updater.info.phase)
    }

    @Test
    fun `nach einem Neustart liegt das geladene Update noch bereit`() {
        updater().apply { look(); start() }
        assertNotNull(installing())
        val again = updater()
        again.look()
        assertEquals("ready", again.info.phase)
        sent = ByteArray(0)
        again.start()
        assertNotNull(installing())
    }

    @Test
    fun `nach der Installation wird aufgeräumt und nichts mehr angeboten`() {
        updater().apply { look(); start() }
        assertNotNull(installing())
        val fresh = updater(own = 5)
        fresh.look()
        assertNull(fresh.info.version)
        assertTrue(fresh.info.checked > 0)
        assertTrue(!dir.exists())
        assertFailsWith<HttpError> { fresh.start() }
    }

    @Test
    fun `eine beschädigte Datei wird nie installiert`() {
        sent = apk.copyOf().also { it[1000] = 0; it[1001] = 0 }
        val updater = updater()
        updater.look()
        updater.start()
        assertTrue("beschädigt" in failure(updater))
        assertNull(installed.peek())
        assertEquals("idle", updater.info.phase)
        sent = apk.copyOf(1000)
        updater.start()
        Thread.sleep(300)
        assertTrue(installed.isEmpty())
        sent = apk
        updater.start()
        assertNotNull(installing())
    }

    @Test
    fun `lädt die allerneueste, auch wenn sie erst nach dem Nachsehen kam`() {
        val updater = updater()
        updater.look()
        newest = 6
        updater.start()
        assertNotNull(installing())
        assertEquals("2.6", updater.info.version)
    }

    @Test
    fun `sagt verständlich, wenn der Server nicht antwortet`() {
        val updater = updater(secret = "falsch")
        val problem = assertFailsWith<java.io.IOException> { updater.look() }
        assertTrue("Internet" in problem.message!!)
        assertEquals(0, updater.info.checked)
        assertNull(updater.info.version)
    }
}

class StudioTest {
    private fun folder() = Files.createTempDirectory("bilder").toFile()

    @Test
    fun `nimmt die Form, die der gewünschten Größe am nächsten kommt`() {
        assertEquals(Shape.SQUARE, Shape.like("1024x1024"))
        assertEquals(Shape.LANDSCAPE, Shape.like("1536x1024"))
        assertEquals(Shape.PORTRAIT, Shape.like("1024 X 1792"))
        for (odd in listOf("", "auto", "0x5", "12", "axb", "1x2x3")) assertEquals(Shape.SQUARE, Shape.like(odd), odd)
        for (shape in Shape.entries) assertTrue(shape.width % 16 == 0 && shape.height % 16 == 0)
    }

    @Test
    fun `der Fortschritt läuft nur vorwärts`() {
        val stages = listOf(
            "loading" to null, "preparing" to null, "conditioning" to null, "sampling" to 0, "sampling" to 2, "sampling" to 4, "vae_decode" to null,
        ).map { (stage, done) ->
            Studio.describe(json.parseToJsonElement("""{"stage":"$stage","completed":$done,"total":${done?.let { 4 }}}""").jsonObject)
        }
        assertNull(stages[0].second)
        val shown = stages.drop(1).map { it.second!! }
        assertEquals(shown.sorted(), shown)
        assertTrue(shown.last() <= 1.0)
        assertNull(Studio.describe(null).second)
    }

    @Test
    fun `die Teile des Bildmodells sind keine Sprachmodelle`() {
        val dir = folder()
        val part = Catalog.pictures.pixels.copy(bytes = 3)
        val store = ModelStore(dir, Catalog.models, parts = listOf(part)) {}
        java.io.File(dir, "models/${part.file}").writeBytes(ByteArray(3))
        assertTrue(store.has(part))
        assertEquals(emptyList(), store.installed())
        assertEquals(part, store.any(part.id))
        assertFailsWith<HttpError> { store.spec(part.id) }
    }

    @Test
    fun `gibt nur Bilder heraus und sagt ohne PC, was fehlt`() {
        val dir = folder()
        val node = Node(DevPlatform("Handy", dir, dir, 8.0))
        java.io.File(dir, "bilder").mkdirs()
        java.io.File(dir, "geheim.png").writeText("x")
        val mine = java.io.File(dir, "bilder/0123456789abcdef.png").apply { writeText("x") }
        assertEquals(mine, node.picture("0123456789abcdef"))
        for (wrong in listOf("../geheim", "..\\geheim", "", "0123456789abcdeg", "p-0123456789abcdef")) assertNull(node.picture(wrong), wrong)
        assertNull(node.info().studio)
        assertEquals(emptyList(), node.studio.view().places)
        val problem = assertFailsWith<HttpError> { node.studio.paint(PaintRequest("Ein Baum")) {} }
        assertTrue("12 GB" in problem.message!!)
        assertFailsWith<HttpError> { node.studio.paint(PaintRequest("  ")) {} }
    }

    @Test
    fun `ein starkes Handy rechnet selbst, aber kleiner`() {
        val dir = folder()
        val node = Node(DevPlatform("Handy", dir, dir, 12.0, paint = java.io.File(dir, "sd-server.exe")))
        val place = node.studio.view().places.single()
        assertEquals(listOf<Any>("phone", true, false), listOf(place.kind, place.here, place.info.installed))
        for (shape in Shape.entries) {
            val (width, height) = node.studio.width(shape) to node.studio.height(shape)
            assertEquals(shape.width, width * 2)
            assertTrue(width % 16 == 0 && height % 16 == 0)
        }
        assertTrue("fehlt noch das Bildmodell" in assertFailsWith<HttpError> { node.studio.paint(PaintRequest("Ein Baum")) {} }.message!!)
        assertFailsWith<HttpError> { node.studio.load("unbekannt") }
    }

    private fun png(width: Int, height: Int) = java.io.ByteArrayOutputStream().also { out ->
        java.io.DataOutputStream(out).apply { write(byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10)); writeInt(13); writeBytes("IHDR"); writeInt(width); writeInt(height) }
    }.toByteArray()

    @Test
    fun `Vorlagen müssen kleine PNG-Bilder sein`() {
        val dir = folder()
        val studio = Node(DevPlatform("Handy", dir, dir, 8.0)).studio
        val base64 = java.util.Base64.getEncoder()
        assertEquals(listOf(640, 438), Studio.size(png(640, 438)))
        val id = studio.add(base64.encodeToString(png(640, 438)))
        assertContentEquals(png(640, 438), java.util.Base64.getDecoder().decode(studio.sample(id)))
        for (wrong in listOf(png(0, 5), png(4000, 3000), png(-1, 5), "GIF89a und noch viel mehr Text".toByteArray(), ByteArray(3))) {
            assertFailsWith<HttpError> { studio.add(base64.encodeToString(wrong)) }
        }
        assertFailsWith<HttpError> { studio.sample("0123456789abcdef") }
        assertEquals("ein  image:C:/geheim.png  Bild", Studio.clean(" ein <image:C:/geheim.png> Bild "))
    }

    @Test
    fun `Bilder für Programme verschwinden nach dreißig Tagen, die im Gespräch bleiben`() {
        val dir = folder()
        val studio = Node(DevPlatform("Handy", dir, dir, 8.0)).studio
        val pictures = java.io.File(dir, "bilder").apply { mkdirs() }
        val long = System.currentTimeMillis() - 31L * 24 * 3600 * 1000
        val old = java.io.File(pictures, "p-0123456789abcdef.png").apply { writeText("x"); setLastModified(long) }
        val fresh = java.io.File(pictures, "p-1123456789abcdef.png").apply { writeText("x") }
        val talk = java.io.File(pictures, "0123456789abcdef.png").apply { writeText("x"); setLastModified(long) }
        studio.tidy()
        assertEquals(listOf(false, true, true), listOf(old, fresh, talk).map { it.exists() })
    }
}
