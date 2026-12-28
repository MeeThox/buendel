package de.buendel.core

import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Woher es neue Fassungen dieser App gibt und wie sie auf das Gerät kommen. */
interface Updates {
    /** Zählt mit jeder Fassung hoch. */
    val code: Long
    val version: String

    /** Nennt die neueste Fassung, mit dem Zusatz "?apk=1" kommt die Datei selbst. */
    val url: String
    val key: String

    /** Übergibt die geprüfte Datei an das System. Das fragt dann selbst noch einmal nach. */
    fun install(file: File)
}

@Serializable
data class UpdateInfo(
    /** Die Fassung, die gerade läuft. */
    val current: String,
    /** Eine neuere Fassung, falls es eine gibt. */
    val version: String? = null,
    val bytes: Long = 0,
    /** idle, loading oder ready */
    val phase: String = "idle",
    /** 0 bis 1 beim Laden. */
    val progress: Double? = null,
    /** Wann zuletzt nachgesehen wurde, in Millisekunden seit 1970. */
    val checked: Long = 0,
    val error: String? = null,
)

/** Sieht nach neuen Fassungen und lädt sie. Installiert wird nur, wenn jemand darauf tippt. */
internal class Updater(private val updates: Updates, private val dir: File, private val log: (String) -> Unit) {
    @Serializable
    private data class Release(val code: Long, val version: String, val size: Long, val sha256: String)

    private val file = File(dir, "Buendel.apk")
    private val busy = AtomicBoolean()
    @Volatile private var release: Release? = null

    @Volatile var info = UpdateInfo(updates.version)
        private set

    fun look() {
        if (!busy.compareAndSet(false, true)) return
        try {
            ask()
        } finally {
            busy.set(false)
        }
    }

    /** Lädt im Hintergrund und öffnet danach die Installation. Liegt die Datei schon da, geht es gleich dorthin. */
    fun start() {
        if (release == null) throw HttpError(409, "Du hast schon die neueste Version.")
        if (!busy.compareAndSet(false, true)) return
        background("update") {
            try {
                info = info.copy(phase = if (info.phase == "ready") "ready" else "loading", error = null)
                // Vielleicht liegt inzwischen eine noch neuere Fassung bereit.
                if (!release!!.let(::intact)) ask()?.let { if (!intact(it)) fetch(it) }
                if (release != null) {
                    info = info.copy(phase = "ready", progress = null, error = null)
                    updates.install(file)
                }
            } catch (e: Exception) {
                log("Update gescheitert: $e")
                val reason = (e as? UpdateException)?.message ?: "Das Update ließ sich nicht installieren."
                info = info.copy(phase = if (info.phase == "ready") "ready" else "idle", progress = null, error = reason)
            } finally {
                busy.set(false)
            }
        }
    }

    private fun ask(): Release? {
        val found = try {
            open("").use { json.decodeFromString(Release.serializer(), it.inputStream.readBytes().decodeToString()) }
        } catch (e: Exception) {
            log("Nach Updates sehen gescheitert: $e")
            throw UpdateException("Der Server für Updates antwortet nicht. Ist dieses Gerät im Internet?")
        }
        val now = System.currentTimeMillis()
        release = found.takeIf { it.code > updates.code }
        val ready = release?.let(::intact) == true
        // Was hier sonst noch liegt, ist schon installiert oder überholt.
        if (!ready) dir.deleteRecursively()
        info = if (release == null) UpdateInfo(updates.version, checked = now)
        else UpdateInfo(updates.version, found.version, found.size, if (ready) "ready" else "idle", checked = now)
        return release
    }

    private fun fetch(wanted: Release) {
        info = info.copy(phase = "loading", progress = 0.0, error = null)
        dir.mkdirs()
        val part = File(dir, "Buendel.apk.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        try {
            open("?apk=1").use { http ->
                part.outputStream().use { out ->
                    val input = http.inputStream
                    val buffer = ByteArray(128 * 1024)
                    while (done <= wanted.size) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        info = info.copy(progress = (done.toDouble() / wanted.size).coerceAtMost(1.0))
                    }
                }
            }
        } catch (e: IOException) {
            log("Update laden gescheitert: $e")
            throw UpdateException(
                if (dir.usableSpace < wanted.size) "Zu wenig Speicherplatz für das Update." else "Die Verbindung ist abgerissen. Versuch es noch einmal.",
            )
        }
        if (done != wanted.size || digest.digest().hex() != wanted.sha256) {
            part.delete()
            throw UpdateException("Das Update kam beschädigt an. Versuch es noch einmal.")
        }
        if (!part.renameTo(file)) throw UpdateException("Das Update ließ sich nicht ablegen.")
    }

    private fun intact(wanted: Release): Boolean {
        if (file.length() != wanted.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().hex() == wanted.sha256
    }

    private fun open(query: String): Answer {
        val http = URL(updates.url + query).openConnection() as HttpURLConnection
        http.connectTimeout = 10_000
        http.readTimeout = 20_000
        http.setRequestProperty("X-Key", updates.key)
        http.setRequestProperty("User-Agent", "Buendel/${updates.version}")
        http.setRequestProperty("Accept-Encoding", "identity")
        if (http.responseCode != 200) {
            http.disconnect()
            throw IOException("Antwort ${http.responseCode}")
        }
        return Answer(http)
    }

    private class Answer(private val http: HttpURLConnection) : AutoCloseable {
        val inputStream: java.io.InputStream = http.inputStream
        override fun close() = http.disconnect()
    }

    private class UpdateException(message: String) : IOException(message)
}
