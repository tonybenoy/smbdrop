package com.tonybenoy.smbdrop.discovery

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

object WakeOnLan {
    private const val PAUSE_MS = 60_000L
    private val lastSent = HashMap<String, Long>()

    /** Six bytes from "aa:bb:cc:dd:ee:ff", "AA-BB-CC-DD-EE-FF" or "aabbccddeeff"; null if it isn't a MAC address. */
    fun parse(mac: String): ByteArray? {
        val t = mac.trim()
        if (!Regex("[0-9a-fA-F]{12}|[0-9a-fA-F]{2}([:-])[0-9a-fA-F]{2}(\\1[0-9a-fA-F]{2}){4}").matches(t)) return null
        val hex = t.filter { it != ':' && it != '-' }
        return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** Six 0xFF bytes, then the address sixteen times. */
    fun packet(mac: ByteArray): ByteArray = ByteArray(6) { 0xFF.toByte() } + ByteArray(96) { mac[it % 6] }

    private fun broadcasts(): List<InetAddress> {
        val local = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }
        }.getOrDefault(emptyList())
        return (local + InetAddress.getByName("255.255.255.255")).distinct()
    }

    /** Broadcast the magic packet. Returns false if the address is invalid or nothing could be sent. Blocking. */
    fun send(mac: String, targets: List<InetAddress> = broadcasts(), ports: List<Int> = listOf(9, 7)): Boolean {
        val data = packet(parse(mac) ?: return false)
        return runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                var sent = false
                for (t in targets) for (p in ports) if (runCatching { socket.send(DatagramPacket(data, data.size, t, p)) }.isSuccess) sent = true
                sent
            }
        }.getOrDefault(false)
    }

    /** As [send], but at most once a minute per address, for automatic retries. */
    fun sendThrottled(mac: String) {
        if (mac.isBlank()) return
        synchronized(lastSent) {
            val now = System.currentTimeMillis()
            if (now - (lastSent[mac] ?: 0) < PAUSE_MS) return
            lastSent[mac] = now
        }
        send(mac)
    }
}
