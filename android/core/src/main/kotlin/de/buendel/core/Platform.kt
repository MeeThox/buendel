package de.buendel.core

import java.io.File
import java.io.InputStream

/** [battery] ist -1, wenn das Gerät keinen Akku hat. [thermal] folgt Android: 0 kühl, 2 warm, ab 3 bremst das Gerät. */
data class Power(val battery: Int, val charging: Boolean, val thermal: Int)

/** Alles, was der Kern vom Gerät wissen muss. */
interface Platform {
    /** "phone" oder "pc". */
    val kind: String get() = "phone"

    /** Anteil des Arbeitsspeichers beim ersten Start. */
    val defaultShare: Int get() = 60

    /** So viele MB merkt sich die Engine frühere Gespräche. Wechseln sich mehrere ab, muss sie keines neu lesen. */
    val talkCache: Int get() = 0

    val defaultName: String
    val chip: String

    /** So viele schnelle Kerne rechnen mit. Langsame Kerne würden die anderen nur aufhalten. */
    val threads: Int
    val dataDir: File

    /** Ein Ordner für Modelle, der bleibt, wenn die App gelöscht wird. Null, solange er nicht erlaubt ist oder nicht gebraucht wird. */
    fun sharedModels(): File? = null

    /** Hier liegen llama.cpp und seine Bibliotheken. */
    val libDir: File
    val serverBinary: File
    val rpcBinary: File

    /** Das Bildprogramm stable-diffusion.cpp. Null, wenn dieses Gerät zu schwach für Bilder ist. */
    val paintBinary: File? get() = null

    /** Die Grafikkarte, falls eine da ist, mit dem Speicher, der gerade frei ist. */
    fun card(): Card? = null

    /** Null, wenn sich die App auf diesem Gerät nicht selbst erneuern kann. */
    val updates: Updates? get() = null

    fun ramTotal(): Long
    fun ramFree(): Long
    fun power(): Power

    /** Datei der Oberfläche oder null. */
    fun asset(path: String): InputStream?

    /** Hält das Gerät wach, solange gerechnet oder geladen wird. */
    fun busy(active: Boolean)
    fun log(message: String)
}
