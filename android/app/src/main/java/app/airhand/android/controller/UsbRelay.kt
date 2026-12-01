package app.airhand.android.controller

import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.TimeUnit

/** USB 共享是点对点链路。只读 USB 接口的 IPv4 邻居，连接前还要用已知指纹验证中转服务器。 */
internal class UsbRelay(private val connectivity: ConnectivityManager) {
    data class Address(val ip: Inet4Address, val prefix: Int) {
        fun contains(peer: Inet4Address): Boolean {
            val a = ip.address
            val b = peer.address
            return a.indices.all { i ->
                val bits = (prefix - i * 8).coerceIn(0, 8)
                val mask = (0xff shl (8 - bits)) and 0xff
                (a[i].toInt() and mask) == (b[i].toInt() and mask)
            }
        }

        override fun toString() = "${ip.hostAddress}/$prefix"
    }

    data class Link(val name: String, val index: Int, val addresses: List<Address>, val networkHandle: Long?)
    data class Peer(val link: Link, val address: String, val source: Address)

    private var needsRoot = false

    @Suppress("DEPRECATION") // Poll the network handles together with the USB interface snapshot.
    fun links(): List<Link> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.name.matches(USB_INTERFACE) && it.isUp }
            if (interfaces.isEmpty()) return emptyList()
            val handles = connectivity.allNetworks.mapNotNull { network ->
                connectivity.getLinkProperties(network)?.interfaceName?.let { it to network.networkHandle }
            }.toMap()
            interfaces.mapNotNull { network ->
                val addresses = network.interfaceAddresses.mapNotNull { address ->
                    (address.address as? Inet4Address)?.let { Address(it, address.networkPrefixLength.toInt()) }
                }.sortedBy { it.ip.hostAddress }
                Link(network.name, network.index, addresses, handles[network.name]).takeIf { addresses.isNotEmpty() }
            }
        } catch (e: SocketException) {
            Log.d(TAG, "Cannot read USB network interfaces", e)
            emptyList()
        }
    }

    fun peers(links: List<Link>, port: Int): List<Peer> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return links.flatMap { link ->
            neighbors(link.name).lineSequence().mapNotNull { line ->
                val fields = line.trim().split(WHITESPACE)
                val macField = fields.indexOf("lladdr")
                if (macField == -1) return@mapNotNull null
                // `nud all` also lists multicast and broadcast MACs as NOARP entries.
                val firstMacByte = fields.getOrNull(macField + 1)?.substringBefore(':')?.toIntOrNull(16)
                if (firstMacByte == null || (firstMacByte and 1) != 0) return@mapNotNull null
                val ip = fields.firstOrNull()?.takeIf { it.matches(IPV4) } ?: return@mapNotNull null
                if (fields.none { it in USABLE_STATES }) return@mapNotNull null
                val peer = java.net.InetAddress.getByName(ip) as Inet4Address
                val source = link.addresses.firstOrNull { it.ip != peer && it.contains(peer) } ?: return@mapNotNull null
                Peer(link, "$ip:$port", source)
            }.toList()
        }.distinct()
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.O)
    private fun neighbors(name: String): String {
        val command = listOf("/system/bin/ip", "-4", "neigh", "show", "dev", name, "nud", "all")
        if (!needsRoot) {
            val direct = read(command)
            if (direct != null) return direct
            needsRoot = true
            Log.d(TAG, "USB neighbor lookup requires su")
        }
        return read(listOf("/system/bin/su", "-c", command.joinToString(" "))).orEmpty()
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.O)
    private fun read(command: List<String>): String? {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            Log.d(TAG, "Cannot run ${command.first()}: ${e.message}")
            return null
        }
        return try {
            if (process.waitFor(700, TimeUnit.MILLISECONDS) && process.exitValue() == 0) {
                process.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (e: IOException) {
            Log.d(TAG, "Cannot read USB neighbors: ${e.message}")
            null
        } finally {
            process.destroy()
        }
    }

    companion object {
        private const val TAG = "airhand"
        val USB_INTERFACE = Regex("(?:rndis|ncm|usb)[0-9]*")
        val IPV4 = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
        val WHITESPACE = Regex("\\s+")
        val USABLE_STATES = setOf("REACHABLE", "STALE", "DELAY", "PROBE", "NOARP", "PERMANENT")
    }
}
