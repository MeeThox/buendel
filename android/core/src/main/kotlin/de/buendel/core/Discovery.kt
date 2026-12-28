package de.buendel.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** Ruf ins WLAN: „Hier bin ich." Enthält nie den Bündelcode. */
@Serializable
data class Beacon(val id: String, val name: String, val port: Int, val tag: String, val v: Int = 2)

/** Findet andere Geräte im selben Netz. */
class Discovery(
    private val beacon: () -> Beacon,
    private val known: () -> List<InetAddress>,
    private val heard: (Beacon, host: String) -> Unit,
) {
    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        bind(InetSocketAddress(PORT))
    }

    fun start() {
        background("discovery-listen") {
            val packet = DatagramPacket(ByteArray(1024), 1024)
            while (!socket.isClosed) {
                try {
                    packet.length = 1024
                    socket.receive(packet)
                    val beacon = json.decodeFromString<Beacon>(String(packet.data, 0, packet.length))
                    if (beacon.v == 2) plainAddress(packet.address)?.let { heard(beacon, it) }
                } catch (_: Exception) {
                    if (!socket.isClosed) Thread.sleep(20)
                }
            }
        }
        background("discovery-call") {
            while (!socket.isClosed) {
                call()
                Thread.sleep(3000)
            }
        }
    }

    private fun call() {
        val data = json.encodeToString(beacon()).toByteArray()
        val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
        runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp }
                .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.forEach(targets::add)
        }
        // Manche Router verschlucken Rundrufe. Bekannte Handys werden deshalb auch direkt angesprochen.
        targets += known()
        targets.forEach { runCatching { socket.send(DatagramPacket(data, data.size, it, PORT)) } }
    }

    fun stop() = socket.close()

    companion object {
        const val PORT = 8766

        /** Manche Systeme verpacken IPv4 in IPv6. Hier kommt immer die einfache Schreibweise heraus. */
        private fun plainAddress(address: InetAddress): String? {
            val bytes = address.address
            val packed = bytes.size == 16 && bytes.take(10).all { it.toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1
            return when {
                bytes.size == 4 -> address.hostAddress
                packed -> InetAddress.getByAddress(bytes.copyOfRange(12, 16)).hostAddress
                else -> null
            }
        }

        /** Ein PC hat oft mehrere Netze, etwa für virtuelle Maschinen. Es zählt das, über das er hinausgeht. */
        private fun routedAddress(): String? = runCatching {
            // Verbindet nur den Anschluss. Gesendet wird dabei nichts.
            DatagramSocket().use {
                it.connect(InetAddress.getByName("192.0.2.1"), 9)
                it.localAddress.takeIf { own -> own is Inet4Address && own.isSiteLocalAddress }?.hostAddress
            }
        }.getOrNull()

        /** Adresse im Heimnetz, WLAN zuerst. */
        fun lanAddress(routed: Boolean = false): String? = (if (routed) routedAddress() else null) ?: runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedByDescending { it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.asSequence() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }
}
