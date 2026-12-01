package app.airhand.android.controller

import app.airhand.android.core.ServerState
import app.airhand.android.data.Settings
import java.util.concurrent.Future

private val ipv4 = Regex("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")
private val hostLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val sha256 = Regex("[0-9a-f]{64}")

internal fun isWifiRelayIp(ip: String): Boolean {
    if (!ipv4.matches(ip)) return false
    val octets = ip.split('.').map(String::toInt)
    if (octets.any { it > 255 }) return false
    val (first, second) = octets
    return (first == 10 && second != 223) ||
        (first == 172 && second in 16..31) || (first == 192 && second == 168)
}

internal fun wifiHostLabel(name: String): String? =
    name.trim().lowercase().removeSuffix(".").removeSuffix(".local").takeIf(hostLabel::matches)

internal val Settings.wifiPin: String?
    get() = fingerprint.ifBlank { learnedFp.orEmpty() }.lowercase()
        .filterNot { it == ':' || it in " \t\r\n\u000B\u000C" }.takeIf(sha256::matches)

internal data class WifiRelayAttempt(val previous: String, val address: String, val pin: String) {
    // Connected comes from the native controller started with this explicit pin.
    fun afterHandshake(settings: Settings, state: ServerState): Settings {
        if (state != ServerState.Connected || settings.server.trim() != previous || settings.wifiPin != pin) return settings
        return settings.copy(server = address, trustedServer = address, trustedFp = pin)
    }
}

/** Try the observed address first, then request .local only if a further address is needed. */
internal class WifiRecovery private constructor(
    private val saved: String,
    private val port: Int,
    private val pin: String,
    learnedIp: String?,
    private var host: String?,
    private val resolve: (String) -> Future<List<String>>,
) {
    private val candidates = ArrayDeque(listOfNotNull(learnedIp))
    private val tried = mutableSetOf(saved)
    private var lookup: Future<List<String>>? = null
    val resolving: Boolean get() = lookup != null

    fun next(): WifiRelayAttempt? {
        lookup?.takeIf { it.isDone }?.let {
            candidates.addAll(it.get())
            lookup = null
        }
        while (candidates.isNotEmpty()) {
            val ip = candidates.removeFirst()
            val address = "$ip:$port"
            if (isWifiRelayIp(ip) && tried.add(address)) return WifiRelayAttempt(saved, address, pin)
        }
        host?.let { lookup = resolve("$it.local") }
        host = null
        return null
    }

    fun cancel() {
        lookup?.cancel(true)
    }

    companion object {
        fun start(settings: Settings, learnedIp: String?, resolve: (String) -> Future<List<String>>): WifiRecovery? {
            val saved = settings.server.trim()
            if (!isWifiRelayIp(saved.substringBeforeLast(':'))) return null
            val port = saved.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val pin = settings.wifiPin ?: return null
            val host = wifiHostLabel(settings.wifiHostName)
            if (learnedIp == null && host == null) return null
            return WifiRecovery(saved, port, pin, learnedIp, host, resolve)
        }
    }
}
