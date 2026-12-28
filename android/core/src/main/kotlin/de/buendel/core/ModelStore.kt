package de.buendel.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class DownloadInfo(
    val modelId: String,
    val done: Long,
    val total: Long,
    val perSecond: Long = 0,
    /** loading, checking, moving oder failed */
    val phase: String = "loading",
    val from: String = "",
    val error: String? = null,
)

/** Eine Quelle für eine Modelldatei, ab einer Stelle lesbar. */
class Source(val label: String, val open: (offset: Long) -> InputStream)

/**
 * Lädt, prüft und verwaltet die Modelldateien auf diesem Gerät.
 *
 * Neben dem eigenen Ordner gibt es auf Handys den gemeinsamen Ordner [shared], sobald er erlaubt ist. Er bleibt, wenn
 * die App gelöscht wird. Nach einer Neuinstallation werden die Modelle dort geprüft und übernommen.
 */
class ModelStore(
    dataDir: File, private val catalog: List<ModelSpec>, private val shared: () -> File? = { null },
    private val parts: List<ModelSpec> = emptyList(), private val log: (String) -> Unit,
) {
    private val dir = File(dataDir, "models").apply { mkdirs() }
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Im gemeinsamen Ordner können auch andere Apps schreiben. Es zählt nur, was seit der Prüfung unverändert ist. */
    private val checkedFile = File(dir, "geprueft.json")
    private val checked = ConcurrentHashMap(runCatching { json.decodeFromString<Map<String, String>>(checkedFile.readText()) }.getOrDefault(emptyMap()))

    /** Was sich nicht verschieben ließ. Der nächste Versuch kommt erst nach einem Neustart. */
    private val stuck = ConcurrentHashMap.newKeySet<String>()

    private class Job(@Volatile var info: DownloadInfo) {
        @Volatile var cancelled = false
        @Volatile var stream: InputStream? = null
        @Volatile var thread: Thread? = null
        val running get() = thread?.isAlive == true
    }

    fun spec(id: String): ModelSpec =
        catalog.firstOrNull { it.id == id } ?: throw HttpError(404, "Dieses Modell gibt es nicht.")

    /** Auch die Teile des Bildmodells, die andere Geräte hier abholen können. */
    fun any(id: String): ModelSpec = parts.firstOrNull { it.id == id } ?: spec(id)

    private fun inside(spec: ModelSpec) = File(dir, spec.file)
    private fun outside(spec: ModelSpec) = shared()?.takeIf { it.isDirectory || it.mkdirs() }?.let { File(it, spec.file) }
    private fun stamp(file: File) = "${file.length()}-${file.lastModified()}"
    private fun trusted(spec: ModelSpec, file: File?) = file != null && file.length() == spec.bytes && checked[spec.id] == stamp(file)

    fun file(spec: ModelSpec): File = inside(spec).takeIf { it.length() == spec.bytes } ?: outside(spec) ?: inside(spec)

    /** Ein angefangener Download geht dort weiter, wo er liegt. */
    private fun part(spec: ModelSpec): File {
        val here = File(dir, spec.file + ".part")
        return if (here.exists()) here else File((outside(spec) ?: here).parentFile, here.name)
    }

    fun has(spec: ModelSpec) = inside(spec).length() == spec.bytes || trusted(spec, outside(spec))

    /** So viel ist von einem angehaltenen oder unterbrochenen Download schon da. */
    fun partial(spec: ModelSpec): Long = if (has(spec)) 0 else part(spec).length()
    fun installed(): List<String> = catalog.filter(::has).map { it.id }
    fun downloads(): List<DownloadInfo> = catalog.mapNotNull(::download)
    fun download(spec: ModelSpec): DownloadInfo? = jobs[spec.id]?.info
    fun loading(): Boolean = jobs.values.any { it.running }
    fun freeDisk(): Long = dir.usableSpace

    /** Startet das Laden im Hintergrund. Läuft es schon, passiert nichts. */
    @Synchronized
    fun start(spec: ModelSpec, peers: () -> List<Source> = { emptyList() }) {
        if (has(spec) || jobs[spec.id]?.running == true) return
        // Von einer früheren Installation: Das Laden entfällt, geprüft wird trotzdem.
        outside(spec)?.takeIf { it.length() == spec.bytes }?.let {
            File(dir, spec.file + ".part").delete()
            it.renameTo(part(spec))
        }
        val got = part(spec).length()
        val need = spec.bytes - got + (200L shl 20)
        if (freeDisk() < need) throw HttpError(507, "Zu wenig Speicherplatz. ${gigabytes(need)} müssen frei sein.")
        val job = Job(DownloadInfo(spec.id, got, spec.bytes))
        jobs[spec.id] = job
        job.thread = background("download-${spec.id}") {
            try {
                fetch(spec, job, peers)
                jobs.remove(spec.id, job)
            } catch (e: Exception) {
                if (job.cancelled) {
                    jobs.remove(spec.id, job)
                } else {
                    log("Laden von ${spec.id} gescheitert: $e")
                    job.info = job.info.copy(phase = "failed", perSecond = 0, error = e.message ?: "Unbekannter Fehler")
                }
            }
        }
    }

    /** Wartet, bis das Modell da ist. */
    fun await(spec: ModelSpec, cancelled: () -> Boolean, progress: (DownloadInfo) -> Unit) {
        while (!has(spec)) {
            if (cancelled()) throw InterruptedException()
            val info = jobs[spec.id]?.info
            if (info?.phase == "failed") throw IOException(info.error)
            if (info != null) progress(info) else if (!has(spec)) throw IOException("Das Laden wurde angehalten.")
            Thread.sleep(300)
        }
    }

    /** Hält an. Der geladene Teil bleibt liegen und wird beim nächsten Mal fortgesetzt. */
    fun cancel(id: String) {
        val job = jobs[id] ?: return
        job.cancelled = true
        runCatching { job.stream?.close() }
        if (!job.running) jobs.remove(id, job)
    }

    fun delete(spec: ModelSpec) {
        val job = jobs[spec.id]
        cancel(spec.id)
        job?.thread?.join(5000)
        for (file in listOfNotNull(inside(spec), outside(spec))) {
            file.delete()
            File(file.path + ".part").delete()
        }
        remember(spec, null)
    }

    /**
     * Übernimmt Modelle aus dem gemeinsamen Ordner und legt die eigenen dort ab, eines nach dem anderen. Nur aufrufen,
     * wenn gerade nichts rechnet, denn dabei wird die alte Datei gelöscht.
     */
    @Synchronized
    fun settle() {
        if (loading() || shared() == null) return
        for (spec in catalog) {
            val here = inside(spec)
            val there = outside(spec) ?: return
            if (here.length() == spec.bytes) {
                if (trusted(spec, there)) here.delete()
                else if (spec.id !in stuck && freeDisk() > spec.bytes + SPARE) return move(spec, here, there)
            } else if (there.length() == spec.bytes && !trusted(spec, there)) {
                return start(spec)
            }
        }
    }

    /** Kopiert und prüft dabei. Das Original bleibt, bis [settle] die geprüfte Kopie sieht. */
    private fun move(spec: ModelSpec, from: File, to: File) {
        val job = Job(DownloadInfo(spec.id, 0, spec.bytes, phase = "moving"))
        jobs[spec.id] = job
        job.thread = background("move-${spec.id}") {
            val part = File(to.path + ".part")
            try {
                val sum = part.outputStream().use { sha256(from, job, it) }
                if (sum != spec.sha256) throw IOException("Die Datei ist beschädigt.")
                if (!part.renameTo(to)) throw IOException("Die Datei ließ sich nicht ablegen.")
                remember(spec, to)
            } catch (e: Exception) {
                part.delete()
                stuck += spec.id
                if (!job.cancelled) log("Verschieben von ${spec.id} gescheitert: $e")
            }
            jobs.remove(spec.id, job)
        }
    }

    private fun remember(spec: ModelSpec, file: File?) {
        if (file == null) checked.remove(spec.id) else checked[spec.id] = stamp(file)
        checkedFile.writeText(json.encodeToString(checked.toMap()))
    }

    private fun fetch(spec: ModelSpec, job: Job, peers: () -> List<Source>) {
        val part = part(spec)
        var failures = 0
        while (part.length() < spec.bytes) {
            // Erst ein anderes Handy im WLAN fragen, das spart Datenvolumen. Nach einem Fehler direkt ins Internet.
            val near = if (failures == 0) peers().firstOrNull() else null
            val source = near ?: Source("Internet") { web(spec, it) }
            val before = part.length()
            try {
                source.open(before).use { input ->
                    job.stream = input
                    append(input, part, spec, job, source.label)
                }
                if (part.length() < spec.bytes) throw IOException("Die Verbindung ist abgerissen.")
            } catch (e: Exception) {
                if (job.cancelled) throw e
                failures = if (part.length() > before) 1 else failures + 1
                if (failures > 6 || e is HttpError) throw e
                Thread.sleep(minOf(30_000L, 1000L shl failures))
            }
        }
        job.info = job.info.copy(phase = "checking", done = 0, perSecond = 0)
        if (sha256(part, job) != spec.sha256) {
            part.delete()
            throw IOException("Die Datei kam beschädigt an. Bitte noch einmal laden.")
        }
        val file = File(part.parentFile, spec.file)
        if (!part.renameTo(file)) throw IOException("Die Datei ließ sich nicht ablegen.")
        if (file.parentFile != dir) remember(spec, file)
    }

    private fun append(input: InputStream, part: File, spec: ModelSpec, job: Job, label: String) {
        RandomAccessFile(part, "rw").use { out ->
            var done = out.length()
            out.seek(done)
            val buffer = ByteArray(256 * 1024)
            var mark = System.nanoTime()
            var markDone = done
            var speed = 0L
            while (done < spec.bytes) {
                if (job.cancelled) throw InterruptedException()
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), spec.bytes - done).toInt())
                if (n < 0) return
                out.write(buffer, 0, n)
                done += n
                val now = System.nanoTime()
                if (now - mark > 700_000_000) {
                    val rate = (done - markDone) * 1_000_000_000 / (now - mark)
                    speed = if (speed == 0L) rate else (speed * 2 + rate) / 3
                    mark = now
                    markDone = done
                }
                job.info = DownloadInfo(spec.id, done, spec.bytes, speed, "loading", label)
            }
        }
    }

    private fun sha256(file: File, job: Job, copy: java.io.OutputStream? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        var done = 0L
        FileInputStream(file).use { input ->
            while (true) {
                if (job.cancelled) throw InterruptedException()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                copy?.write(buffer, 0, n)
                done += n
                job.info = job.info.copy(done = done)
            }
        }
        return digest.digest().hex()
    }

    private fun web(spec: ModelSpec, offset: Long): InputStream {
        val http = URL(spec.url).openConnection() as HttpURLConnection
        http.connectTimeout = 15_000
        http.readTimeout = 30_000
        http.setRequestProperty("Range", "bytes=$offset-")
        http.setRequestProperty("Accept-Encoding", "identity")
        val status = http.responseCode
        if (status in listOf(401, 403, 404)) throw HttpError(502, "Das Modell ist im Netz nicht mehr zu finden ($status).")
        if (status != 206 && !(status == 200 && offset == 0L)) throw IOException("Der Server antwortet mit $status.")
        return http.inputStream
    }

    private companion object {
        /** Bleibt beim Verschieben auf dem Gerät mindestens frei. */
        const val SPARE = 1L shl 30
    }
}

fun gigabytes(bytes: Long): String = "%.1f GB".format(Locale.GERMANY, bytes / 1e9)
