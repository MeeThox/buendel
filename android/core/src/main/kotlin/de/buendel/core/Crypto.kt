package de.buendel.core

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal val random = SecureRandom()

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

fun randomToken(bytes: Int = 24): String = ByteArray(bytes).also(random::nextBytes).hex()

/** Zehn Zeichen ohne verwechselbare Buchstaben (kein I, O, 0, 1). Das sind 50 Bit. */
object BundleCode {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val LENGTH = 10

    fun generate(): String = String(CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })

    fun normalize(raw: String): String? {
        val code = raw.uppercase().filter { it.isLetterOrDigit() }
        return code.takeIf { it.length == LENGTH && it.all(ALPHABET::contains) }
    }

    fun pretty(code: String): String = code.chunked(LENGTH / 2).joinToString("-")
}

/** Alles, was sich aus dem Bündelcode ergibt. Der Code selbst geht nie über das Netz. */
class BundleKey private constructor(val code: String, private val master: ByteArray) {
    /** Kennzeichen für die Suche im WLAN. Verrät den Code nicht. */
    val tag: String = mac("tag").copyOf(8).hex()

    fun mac(label: String, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(master, "HmacSHA256"))
        mac.update(label.toByteArray())
        parts.forEach(mac::update)
        return mac.doFinal()
    }

    companion object {
        fun derive(code: String): BundleKey {
            val spec = PBEKeySpec(code.toCharArray(), "buendel-v2".toByteArray(), 120_000, 256)
            return BundleKey(code, SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
        }
    }
}

class WrongCodeException : IOException("Das andere Gerät hat einen anderen Bündelcode.")

/**
 * Verschlüsselte Leitung zwischen zwei Handys. Beide Seiten beweisen, dass sie den Bündelcode kennen,
 * danach läuft alles über AES-GCM. Nötig, weil der Rechendienst von llama.cpp selbst keinen Schutz hat.
 */
class SecureChannel private constructor(
    private val socket: Socket,
    rawIn: InputStream,
    rawOut: OutputStream,
    readKey: ByteArray,
    writeKey: ByteArray,
) : Closeable {
    val input: InputStream = SealedInput(rawIn, readKey)
    val output: OutputStream = SealedOutput(rawOut, writeKey)

    fun readTimeout(ms: Int) {
        socket.soTimeout = ms
    }

    override fun close() = socket.close()

    companion object {
        val MAGIC = "BND2".toByteArray()
        private const val NONCE = 16

        /** [target] sagt der Gegenseite, wohin die Leitung führt: H für die API, R für den Rechendienst. */
        fun connect(host: String, port: Int, key: BundleKey, target: Char, timeoutMs: Int): SecureChannel {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val mine = ByteArray(NONCE).also(random::nextBytes)
                output.write(MAGIC + mine)
                output.flush()
                val theirs = input.readExactly(NONCE)
                val proof = input.readExactly(32)
                if (!MessageDigest.isEqual(proof, key.mac("server", mine, theirs))) throw WrongCodeException()
                output.write(key.mac("client", mine, theirs))
                output.flush()
                val channel = SecureChannel(
                    socket, input, output,
                    readKey = key.mac("s2c", mine, theirs),
                    writeKey = key.mac("c2s", mine, theirs),
                )
                channel.output.write(target.code)
                channel.output.flush()
                return channel
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }

        /** Das Magic wurde schon gelesen. */
        fun accept(socket: Socket, input: InputStream, key: BundleKey): Pair<Char, SecureChannel> {
            socket.soTimeout = 10_000
            val output = socket.getOutputStream()
            val theirs = input.readExactly(NONCE)
            val mine = ByteArray(NONCE).also(random::nextBytes)
            output.write(mine + key.mac("server", theirs, mine))
            output.flush()
            val proof = input.readExactly(32)
            if (!MessageDigest.isEqual(proof, key.mac("client", theirs, mine))) throw WrongCodeException()
            val channel = SecureChannel(
                socket, input, output,
                readKey = key.mac("c2s", theirs, mine),
                writeKey = key.mac("s2c", theirs, mine),
            )
            val target = channel.input.read()
            if (target < 0) throw EOFException()
            return target.toChar() to channel
        }
    }
}

private const val MAX_FRAME = 64 * 1024
private const val TAG_BYTES = 16

private fun nonce(counter: Long) =
    GCMParameterSpec(TAG_BYTES * 8, ByteBuffer.allocate(12).putInt(0).putLong(counter).array())

private class SealedOutput(private val raw: OutputStream, key: ByteArray) : OutputStream() {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val frame = ByteArray(4 + MAX_FRAME + TAG_BYTES)
    private var counter = 0L

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        var at = off
        var left = len
        while (left > 0) {
            val size = minOf(left, MAX_FRAME)
            cipher.init(Cipher.ENCRYPT_MODE, key, nonce(counter++))
            val sealed = cipher.doFinal(b, at, size, frame, 4)
            ByteBuffer.wrap(frame).putInt(sealed)
            raw.write(frame, 0, 4 + sealed)
            at += size
            left -= size
        }
    }

    override fun flush() = raw.flush()
    override fun close() = raw.close()
}

private class SealedInput(private val raw: InputStream, key: ByteArray) : InputStream() {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val sealed = ByteArray(MAX_FRAME + TAG_BYTES)
    private val plain = ByteArray(MAX_FRAME + TAG_BYTES)
    private var at = 0
    private var end = 0
    private var counter = 0L

    override fun read(): Int {
        if (at == end && !fill()) return -1
        return plain[at++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (at == end && !fill()) return -1
        val n = minOf(len, end - at)
        System.arraycopy(plain, at, b, off, n)
        at += n
        return n
    }

    override fun available(): Int = end - at

    private fun fill(): Boolean {
        val first = raw.read()
        if (first < 0) return false
        val size = ByteBuffer.wrap(byteArrayOf(first.toByte()) + raw.readExactly(3)).int
        if (size <= TAG_BYTES || size > sealed.size) throw IOException("Leitung gestört")
        raw.readExactly(sealed, size)
        cipher.init(Cipher.DECRYPT_MODE, key, nonce(counter++))
        end = cipher.doFinal(sealed, 0, size, plain, 0)
        at = 0
        return true
    }

    override fun close() = raw.close()
}

internal fun InputStream.readExactly(size: Int): ByteArray = ByteArray(size).also { readExactly(it, size) }

internal fun InputStream.readExactly(into: ByteArray, size: Int) {
    var at = 0
    while (at < size) {
        val n = read(into, at, size - at)
        if (n < 0) throw EOFException()
        at += n
    }
}
