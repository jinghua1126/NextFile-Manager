package com.nextfile.manager.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Scans the local subnet for hosts exposing SMB / FTP file-sharing ports. */
object LanScanner {

    private val probes = listOf(
        445 to ShareType.SMB,
        139 to ShareType.SMB,
        21 to ShareType.FTP,
    )

    private data class LocalNet(val addr: InetAddress, val prefix: Int)

    /** Returns a list of reachable LAN hosts with detected services. */
    fun scan(timeoutMs: Long = 12000): List<LanDevice> {
        val net = localNet() ?: return emptyList()
        val baseInt = bytesToInt(net.addr.address)
        // Only ever sweep *our* /24, whatever the interface reports.
        //
        // A /16 (some corporate Wi-Fi, and several VPN drivers) meant 65 534
        // hosts x 3 ports queued into a 32-thread pool: the scan answered
        // "nothing found" after 12 s while tens of thousands of probes kept
        // running in the background, and the send page felt dead for the next
        // minute. A file server on the same segment is what this is looking
        // for, and that is always within the /24 we are sitting in.
        val range = 24
        val mask = 0xFFFFFFFF.toInt() shl (32 - range)
        val network = baseInt and mask
        val hostCount = 1 shl (32 - range)

        val found = ConcurrentHashMap<String, MutableSet<Pair<Int, ShareType>>>()
        val pool = Executors.newFixedThreadPool(32)
        for (i in 1 until hostCount) {
            val target = network or i
            if (target == baseInt) continue
            val ip = intToAddress(target) ?: continue
            pool.submit { probe(ip, found) }
        }
        pool.shutdown()
        pool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)

        return found.map { (ip, services) ->
            val svcs = services.sortedBy { it.first }
            val smb = svcs.any { it.second == ShareType.SMB }
            val name = if (smb) SmbClient.resolveName(ip) ?: ip else ip
            LanDevice(name, ip, svcs)
        }.sortedBy { it.host }
    }

    private fun probe(ip: InetAddress, found: ConcurrentHashMap<String, MutableSet<Pair<Int, ShareType>>>) {
        for ((port, type) in probes) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(ip.hostAddress, port), 200)
                    found.computeIfAbsent(ip.hostAddress) {
                        ConcurrentHashMap.newKeySet()
                    }.add(port to type)
                }
            } catch (e: Exception) {
                // host down or port closed
            }
        }
    }

    /** First non-loopback private IPv4 address (Wi-Fi / Ethernet) with its prefix length. */
    private fun localNet(): LocalNet? {
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (!ni.isUp || ni.isLoopback) return@forEach
                ni.interfaceAddresses.forEach { ia ->
                    val a = ia.address ?: return@forEach
                    val b = a.address
                    if (b.size == 4) {
                        val isPrivate = (b[0].toInt() and 0xFF) == 10 ||
                            ((b[0].toInt() and 0xFF) == 172 && (b[1].toInt() and 0xF0) == 16) ||
                            ((b[0].toInt() and 0xFF) == 192 && (b[1].toInt() and 0xFF) == 168)
                        if (isPrivate) return LocalNet(a, ia.networkPrefixLength.toInt())
                    }
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return null
    }

    private fun bytesToInt(b: ByteArray): Int =
        ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)

    private fun intToAddress(v: Int): InetAddress? = try {
        InetAddress.getByAddress(
            byteArrayOf(
                (v shr 24 and 0xFF).toByte(),
                (v shr 16 and 0xFF).toByte(),
                (v shr 8 and 0xFF).toByte(),
                (v and 0xFF).toByte(),
            )
        )
    } catch (e: Exception) {
        null
    }
}
