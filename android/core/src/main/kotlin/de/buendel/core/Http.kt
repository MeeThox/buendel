package de.buendel.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.URLDecoder

/** Woher eine Anfrage kommt und was sie deshalb darf. */
enum class Trust {
    /** Ohne Anmeldung: nur Oberfläche laden und anmelden. */
    NONE,

    /** Ein anderes Handy im Bündel, über die verschlüsselte Leitung. */
    PEER,

    /** Die App auf diesem Handy. */
    LOCAL,

    /** Ein Browser am PC, mit PIN angemeldet. */
    BROWSER,

    /** Ein Programm mit API-Schlüssel. */
    API,
}

private val BEARER = Regex("^bearer\\s+", RegexOption.IGNORE_CASE)

class HttpError(val status: Int, message: String) : Exception(message)

class Request(
    val method: String,
    val path: String,
    private val headers: Map<String, String>,
    private val body: InputStream,
    private val length: Long,
    val remote: InetAddress?,
) {
    var trust: Trust = Trust.NONE

    fun header(name: String): String? = headers[name]

    /** Anthropic-Programme schicken den Schlüssel in einem eigenen Feld. */
    val bearer: String?
        get() = headers["authorization"]?.replaceFirst(BEARER, "")?.trim()?.ifEmpty { null } ?: headers["x-api-key"]?.trim()

    fun text(limit: Int = 4 * 1024 * 1024): String {
        if (headers["transfer-encoding"]?.lowercase() == "chunked") return pieces(limit)
        if (length <= 0) return ""
        if (length > limit) throw HttpError(413, "Die Anfrage ist zu groß.")
        return String(body.readExactly(length.toInt()), Charsets.UTF_8)
    }

    /** Manche Programme schicken ihre Anfrage in Stücken, jedes mit seiner Länge davor. */
    private fun pieces(limit: Int): String {
        val all = ByteArrayOutputStream()
        while (true) {
            val size = line().substringBefore(';').trim().toIntOrNull(16)?.takeIf { it >= 0 } ?: throw HttpError(400, "Ungültige Anfrage.")
            if (size > limit - all.size()) throw HttpError(413, "Die Anfrage ist zu groß.")
            if (size == 0) break
            all.write(body.readExactly(size))
            line()
        }
        while (line().isNotEmpty()) Unit
        return all.toString("UTF-8")
    }

    private fun line(): String = buildString {
        while (length < 1024) {
            val c = body.read()
            if (c < 0) throw IOException("Die Anfrage bricht ab.")
            if (c == '\n'.code) return@buildString
            if (c != '\r'.code) append(c.toChar())
        }
    }

    companion object {
        fun read(input: InputStream, remote: InetAddress?): Request? {
            val lines = (readHead(input) ?: return null).split("\r\n")
            val start = lines[0].split(" ")
            if (start.size < 3) throw HttpError(400, "Ungültige Anfrage.")
            val headers = parseHeaders(lines)
            val path = URLDecoder.decode(start[1].substringBefore('?').replace("+", "%2B"), "UTF-8")
            return Request(start[0].uppercase(), path, headers, input, headers["content-length"]?.toLongOrNull() ?: 0, remote)
        }
    }
}

class Exchange(val request: Request, raw: OutputStream, private val hungUp: () -> Boolean = { false }) {
    private val out = BufferedOutputStream(raw, 32 * 1024)
    private var sink: EventSink? = null
    var started = false
        private set

    /** Wahr, wenn die Gegenseite nicht mehr auf eine Antwort wartet. */
    fun gone(): Boolean = hungUp()

    fun bytes(status: Int, type: String, body: ByteArray) {
        head(status, type, body.size.toLong())
        if (request.method != "HEAD") out.write(body)
        out.flush()
    }

    fun json(body: String, status: Int = 200) = bytes(status, "application/json; charset=utf-8", body.toByteArray())

    fun stream(input: InputStream, length: Long) {
        head(200, "application/octet-stream", length)
        input.copyTo(out, 256 * 1024)
        out.flush()
    }

    /** Server-Sent Events. Die Verbindung endet mit der Antwort. */
    fun events(): EventSink = sink ?: run {
        head(200, "text/event-stream; charset=utf-8", null)
        out.flush()
        EventSink(out).also { sink = it }
    }

    private fun head(status: Int, type: String, length: Long?) {
        started = true
        val text = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(if (status < 400) "OK" else "Error").append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            if (length != null) append("Content-Length: ").append(length).append("\r\n")
            append("X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(text.toByteArray(Charsets.ISO_8859_1))
    }
}

class EventSink(private val out: OutputStream) {
    @Synchronized
    fun send(data: String) {
        out.write("data: $data\n\n".toByteArray())
        out.flush()
    }

    /** Ein Lebenszeichen, das Programme überlesen. */
    @Synchronized
    fun sign() {
        out.write(": noch da\n\n".toByteArray())
        out.flush()
    }

    /** Reicht einen fertigen Strom weiter, jedes Stück sofort. */
    fun copy(from: InputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return
            out.write(buffer, 0, n)
            out.flush()
        }
    }
}

/** Antwort eines anderen Handys. */
class PeerResponse(val status: Int, val type: String, val body: InputStream, private val channel: SecureChannel) : Closeable {
    fun text(): String = ByteArrayOutputStream().also { body.copyTo(it) }.toString("UTF-8")

    override fun close() = channel.close()
}

object PeerClient {
    fun open(
        host: String, port: Int, key: BundleKey, method: String, path: String,
        body: String? = null, headers: Map<String, String> = emptyMap(), connectMs: Int = 4000, readMs: Int = 15_000, attach: (AutoCloseable) -> Unit = {},
    ): PeerResponse {
        val channel = SecureChannel.connect(host, port, key, 'H', connectMs)
        try {
            attach(channel)
            channel.readTimeout(readMs)
            val payload = body?.toByteArray() ?: ByteArray(0)
            val head = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Content-Length: ").append(payload.size).append("\r\n")
                headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                append("\r\n")
            }
            channel.output.write(head.toByteArray(Charsets.ISO_8859_1) + payload)
            channel.output.flush()
            val input = BufferedInputStream(channel.input, 64 * 1024)
            val lines = (readHead(input) ?: throw IOException("Keine Antwort")).split("\r\n")
            val status = lines[0].split(" ").getOrNull(1)?.toIntOrNull() ?: throw IOException("Ungültige Antwort")
            return PeerResponse(status, parseHeaders(lines)["content-type"] ?: "application/json", input, channel)
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }
}

private fun parseHeaders(lines: List<String>): Map<String, String> = lines.drop(1).mapNotNull {
    val split = it.indexOf(':')
    if (split <= 0) null else it.substring(0, split).trim().lowercase() to it.substring(split + 1).trim()
}.toMap()

private fun readHead(input: InputStream): String? {
    val buffer = ByteArrayOutputStream(512)
    var tail = 0
    while (buffer.size() < 32 * 1024) {
        val b = input.read()
        if (b < 0) return null
        buffer.write(b)
        tail = (tail shl 8) or b
        if (tail == 0x0d0a0d0a) return buffer.toString("ISO-8859-1").trimEnd()
    }
    throw HttpError(431, "Der Kopf der Anfrage ist zu groß.")
}
