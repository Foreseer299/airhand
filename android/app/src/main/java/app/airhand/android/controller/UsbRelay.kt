package app.airhand.android.controller

import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.TimeUnit

/** USB 共享是点对点链路。只读 USB 接口的 IPv4 邻居，连接前还要用已知指纹验证中转服务器。 */
internal class UsbRelay {
    private var needsRoot = false

    fun address(port: Int): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val usb = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().firstOrNull { network ->
                network.name.matches(USB_INTERFACE) && network.isUp &&
                    network.inetAddresses.toList().any { it is Inet4Address }
            }
        } catch (e: SocketException) {
            Log.d(TAG, "Cannot read USB network interfaces", e)
            null
        } ?: return null

        val command = listOf("/system/bin/ip", "-4", "neigh", "show", "dev", usb.name)
        val neighbors = if (needsRoot) {
            read(listOf("/system/bin/su", "-c", command.joinToString(" ")))
        } else {
            read(command) ?: run {
                needsRoot = true
                Log.d(TAG, "USB neighbor lookup requires su")
                read(listOf("/system/bin/su", "-c", command.joinToString(" ")))
            }
        }
        return neighbors?.lineSequence()?.mapNotNull { line ->
            val fields = line.trim().split(WHITESPACE)
            fields.firstOrNull()?.takeIf { ip ->
                ip.matches(IPV4) && "lladdr" in fields && fields.last() in USABLE_STATES
            }
        }?.firstOrNull()?.let { "$it:$port" }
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

    private companion object {
        const val TAG = "airhand"
        val USB_INTERFACE = Regex("(?:rndis|ncm|usb)[0-9]*")
        val IPV4 = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
        val WHITESPACE = Regex("\\s+")
        val USABLE_STATES = setOf("REACHABLE", "STALE", "DELAY", "PROBE", "PERMANENT")
    }
}
