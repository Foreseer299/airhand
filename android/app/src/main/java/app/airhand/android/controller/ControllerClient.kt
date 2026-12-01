package app.airhand.android.controller

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import app.airhand.android.core.MediaTransport
import app.airhand.android.core.Native
import app.airhand.android.core.Problem
import app.airhand.android.core.ServerState
import app.airhand.android.data.Settings
import app.airhand.android.data.SettingsStore
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/**
 * 控制端与中转服务器的连接（Rust 的 `ControllerService`）：应用在前台、或者有会话时保持连接，
 * 掉线后 Rust 那边自动重连。应用退到后台、也没有会话一段时间后断开，省电。
 */
class ControllerClient(private val context: Context, private val settings: SettingsStore) {
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val lock = Any()
    private var observedWifi: Pair<String, String>? = null

    internal data class Connection(val handle: Long, val usb: UsbRelay.Peer?)
    @Volatile internal var usbConnected: Boolean? = null
        private set
    @Volatile internal var usbStatus: Pair<String, String?>? = null
        private set
    private var usbConfigured = false
    private var usbNetworkFunction = false
    private var usbRestoreAttempted = false
    private val _usbEvents = MutableSharedFlow<Pair<String, String?>>(extraBufferCapacity = 16)
    internal val usbEvents = _usbEvents.asSharedFlow()

    init {
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val connected = intent.getBooleanExtra("connected", false)
                val configured = intent.getBooleanExtra("configured", false)
                val networkFunction = intent.getBooleanExtra("rndis", false) || intent.getBooleanExtra("ncm", false)
                if (connected == usbConnected && configured == usbConfigured && networkFunction == usbNetworkFunction) return
                usbConnected = connected
                usbConfigured = configured
                usbNetworkFunction = networkFunction
                _usbEvents.tryEmit("usb_state_changed" to "connected=$connected configured=$configured tetherFunction=$networkFunction")
                if (usbConnected == false) usbRestoreAttempted = false
                updateUsbTetherSetting()
            }
        }, IntentFilter("android.hardware.usb.action.USB_STATE"), ContextCompat.RECEIVER_EXPORTED)
    }

    internal fun updateUsbTetherSetting() {
        if (!settings.value.restoreUsbTether || Build.DEVICE != "TB522FU" ||
            usbConnected != true || !usbConfigured || usbNetworkFunction || usbRestoreAttempted) return
        usbRestoreAttempted = true
        thread(name = "airhand-usb-tether", isDaemon = true) {
            try {
                val command = context.assets.open("usb-tether-restore.sh").bufferedReader().use { it.readText() }
                val process = ProcessBuilder("/system/bin/su", "-c", command).redirectErrorStream(true).start()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    val detail = process.inputStream.bufferedReader().use { it.readText().trim() }
                    Log.i(TAG, "USB tether restore exit=${process.exitValue()}: $detail")
                    _usbEvents.tryEmit("usb_tether_restore" to "exit=${process.exitValue()} $detail")
                } else {
                    process.destroy()
                    Log.w(TAG, "USB tether restore timed out")
                    _usbEvents.tryEmit("usb_tether_restore" to "timeout")
                }
            } catch (e: IOException) {
                Log.w(TAG, "USB tether restore requires root", e)
                _usbEvents.tryEmit("usb_tether_restore" to e.message)
            }
        }
    }

    @Suppress("DEPRECATION") // An active VPN can exclude the app from the default VPN network.
    internal fun hasVpn(): Boolean = connectivity.allNetworks.any { network ->
        connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    } || NetworkInterface.getByName("tun0") != null

    @Volatile
    private var active = Connection(0L, null)
    @Volatile
    private var worker: Thread? = null
    private var foreground = false
    private var users = 0
    private val main = Handler(Looper.getMainLooper())
    private val stopLater = Runnable {
        synchronized(lock) {
            if (!foreground && users == 0) stopLocked()
        }
    }

    private val _server = MutableStateFlow<ServerState>(ServerState.Connecting)
    val server: StateFlow<ServerState> = _server.asStateFlow()
    private val _route = MutableStateFlow<String?>(null)
    val route: StateFlow<String?> = _route.asStateFlow()

    private val _hostOnline = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** 在等的被控端（6 位控制码）重新上线了 */
    val hostOnline: SharedFlow<String> = _hostOnline.asSharedFlow()

    /** 应用进入 / 离开前台 */
    fun setForeground(fg: Boolean) = synchronized(lock) {
        foreground = fg
        if (fg) {
            main.removeCallbacks(stopLater)
            startLocked()
        } else if (users == 0) {
            main.removeCallbacks(stopLater)
            main.postDelayed(stopLater, IDLE_STOP_MS)
        }
    }

    /** 会话开始用这条连接（会话结束时 [release]） */
    fun acquire() = synchronized(lock) {
        users++
        main.removeCallbacks(stopLater)
        startLocked()
    }

    fun release() = synchronized(lock) {
        users = (users - 1).coerceAtLeast(0)
        if (users == 0 && !foreground) {
            main.removeCallbacks(stopLater)
            main.postDelayed(stopLater, IDLE_STOP_MS)
        }
    }

    /** 服务器设置变了：用新设置重新连接（正在进行的会话会断开） */
    fun restart() = synchronized(lock) {
        stopLocked()
        if (foreground || users > 0) startLocked()
    }

    private fun startLocked() {
        if (worker != null) return
        val s = settings.value
        _server.value = ServerState.Connecting
        val task = thread(start = false, name = "airhand-ctl-events", isDaemon = true) { pump(s) }
        worker = task
        task.start()
    }

    private fun open(s: Settings, address: String, fingerprint: String, peer: UsbRelay.Peer? = null): Long {
        val cfg = JSONObject()
            .put("server", address)
            .put("fingerprint", fingerprint)
            .put("trust", s.trustJson())
            .put("name", settings.deviceName())
            .put("os", osName())
            // 本机的端到端加密身份：配对过的电脑靠它认出本机
            .put("identity", settings.identity())
        if (peer != null) {
            cfg.put("androidUsb", JSONObject()
                .put("source", peer.source.ip.hostAddress)
                .put("prefix", peer.source.prefix)
                .put("network", peer.link.networkHandle))
        }
        return Native.ctlStart(cfg.toString())
    }

    private fun stopLocked() {
        worker = null
        replaceHandle(Connection(0L, null))
        _route.value = null
        usbStatus = null
        _server.value = ServerState.Connecting
    }

    private fun replaceHandle(next: Connection) {
        val previous = active
        active = next
        if (previous.handle != 0L) Native.ctlStop(previous.handle)
    }

    private data class UsbProbe(val peer: UsbRelay.Peer, val handle: Long, val deadline: Long)
    private data class WifiProbe(val target: WifiRelayAttempt, val handle: Long, val deadline: Long)

    private fun pump(s: Settings) {
        val owner = Thread.currentThread()
        var wifi = s.server.trim()
        val port = wifi.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
        val usb = UsbRelay(connectivity)
        var currentUsb: UsbRelay.Peer? = null
        var lastUsb: UsbRelay.Peer? = null
        var links = emptyList<UsbRelay.Link>()
        var peers = emptyList<UsbRelay.Peer>()
        var probe: UsbProbe? = null
        val retryAt = mutableMapOf<UsbRelay.Peer, Long>()
        var checkAt = 0L
        var wifiState: ServerState = ServerState.Connecting
        var wifiCheckAt = 0L
        var wifiRecoveryTried = false
        var recoveryDeadline = 0L
        var wifiRecovery: WifiRecovery? = null
        var wifiProbe: WifiProbe? = null

        fun stopWifiRecovery() {
            wifiProbe?.let { Native.ctlStop(it.handle) }
            wifiProbe = null
            wifiRecovery?.cancel()
            wifiRecovery = null
        }

        fun openSavedWifi(): Boolean {
            wifiState = ServerState.Connecting
            wifiCheckAt = SystemClock.elapsedRealtime() + WIFI_CONNECT_MS
            wifiRecoveryTried = false
            val config = settings.value
            return switchTo(owner, open(config, wifi, config.fingerprint), null)
        }

        try {
            if (!openSavedWifi()) return
            while (worker === owner) {
                val now = SystemClock.elapsedRealtime()
                if (now >= checkAt) {
                    checkAt = now + USB_CHECK_MS
                    val detected = usb.links()
                    if (detected != links) {
                        Log.i(TAG, "USB IPv4 links: $detected")
                        links = detected
                        retryAt.keys.removeAll { it.link !in links }
                    }
                    if (currentUsb?.let { it.link !in links } == true) {
                        Log.i(TAG, "USB link removed, returning to Wi-Fi $wifi")
                        currentUsb = null
                        if (!openSavedWifi()) return
                    }
                    // Keep the Wi-Fi controller running while a USB candidate does the pinned handshake.
                    val pin = settings.value.wifiPin
                    if (currentUsb == null && probe == null && pin != null && port != null) {
                        val detectedPeers = usb.peers(links, port).filter { it.address != wifi }
                        if (detectedPeers != peers) {
                            Log.i(TAG, "USB relay candidates: $detectedPeers")
                            peers = detectedPeers
                        }
                        // The neighbor cache can be empty just after reconnecting to the same subnet.
                        val remembered = lastUsb?.let { previous ->
                            links.firstOrNull { it.name == previous.link.name && it.addresses == previous.link.addresses }
                                ?.let { previous.copy(link = it) }
                        }
                        val candidates = if (remembered == null) peers else peers + remembered
                        retryAt.keys.retainAll(candidates.toSet())
                        val peer = candidates.asSequence().filter { now >= (retryAt[it] ?: 0L) }
                            .minByOrNull { retryAt[it] ?: 0L }
                        if (peer != null) {
                            retryAt[peer] = now + USB_RETRY_MS
                            probe = try {
                                Log.d(TAG, "Probing USB relay ${peer.address} on ${peer.link.name}")
                                val candidate = open(s, peer.address, pin, peer)
                                UsbProbe(peer, candidate, SystemClock.elapsedRealtime() + USB_CONNECT_MS)
                            } catch (e: IllegalArgumentException) {
                                Log.w(TAG, "Cannot probe USB relay ${peer.address}: ${e.message}")
                                null
                            }
                        }
                    }
                    usbStatus = links.firstOrNull()?.let { link ->
                        link.name to (currentUsb ?: peers.firstOrNull { it.link == link })?.address?.substringBeforeLast(':')
                    }
                }

                probe?.let { candidate ->
                    val state = event(candidate.handle, 0)?.takeIf { it.optString("type") == "server" }
                        ?.let { ServerState.parse(it.getJSONObject("state")) }
                    val failure = when {
                        candidate.peer.link !in links -> "USB link removed"
                        state is ServerState.Disconnected -> state.reason.kind
                        state == ServerState.Connected -> {
                            probe = null
                            if (!switchTo(owner, candidate.handle, candidate.peer)) return
                            stopWifiRecovery()
                            currentUsb = candidate.peer
                            lastUsb = candidate.peer
                            usbStatus = candidate.peer.link.name to candidate.peer.address.substringBeforeLast(':')
                            null
                        }
                        now >= candidate.deadline -> "handshake timed out"
                        else -> null
                    }
                    if (failure != null) {
                        probe = null
                        Native.ctlStop(candidate.handle)
                        retryAt[candidate.peer] = if (failure == "certMismatch") Long.MAX_VALUE else now + USB_RETRY_MS
                        Log.i(TAG, "USB relay ${candidate.peer.address} unavailable ($failure), keeping Wi-Fi $wifi")
                    }
                }

                val e = event(active.handle, 250)
                var usbLost = false
                synchronized(lock) {
                    if (worker !== owner) return
                    when (e?.optString("type")) {
                        "server" -> {
                            val state = ServerState.parse(e.getJSONObject("state"))
                            val peer = currentUsb
                            if (peer == null) wifiState = state
                            else if (state is ServerState.Disconnected) usbLost = true
                            else publish(state, "USB · ${peer.address}")
                        }
                        "hostOnline" -> _hostOnline.tryEmit(e.optInt("code").toString())
                        "serverTrust" -> settings.learnTrust(e.optString("server"), e.optString("fp"))
                        "identity" -> settings.learnIdentity(e.optString("key"))
                    }
                }
                if (usbLost) {
                    Log.i(TAG, "USB relay ${currentUsb?.address} lost, returning to Wi-Fi $wifi")
                    currentUsb?.let { retryAt[it] = SystemClock.elapsedRealtime() + USB_RETRY_MS }
                    currentUsb = null
                    if (!openSavedWifi()) return
                }
                if (currentUsb != null) continue

                if (wifiState == ServerState.Connected) {
                    stopWifiRecovery()
                    wifiCheckAt = Long.MAX_VALUE
                    wifiRecoveryTried = false
                } else if (!wifiRecoveryTried && (now >= wifiCheckAt || wifiState is ServerState.Disconnected)) {
                    wifiRecoveryTried = true
                    val observed = synchronized(lock) { observedWifi?.takeIf { it.first == wifi }?.second }
                    wifiRecovery = WifiRecovery.start(settings.value, observed, ::resolveWifi)
                    recoveryDeadline = now + WIFI_RECOVERY_MS
                }

                wifiRecovery?.let { recovery ->
                    wifiProbe?.let { candidate ->
                        val state = event(candidate.handle, 0)?.takeIf { it.optString("type") == "server" }
                            ?.let { ServerState.parse(it.getJSONObject("state")) }
                        if (state == ServerState.Connected) synchronized(lock) {
                            if (worker !== owner) return
                            wifiProbe = null
                            stopWifiRecovery()
                            var verified = false
                            settings.update { current ->
                                candidate.target.afterHandshake(current, state).also { verified = it != current }
                            }
                            if (verified) {
                                wifi = candidate.target.address
                                wifiState = state
                                if (!switchTo(owner, candidate.handle, null)) return
                                publish(state, "Wi-Fi · $wifi")
                            } else {
                                Native.ctlStop(candidate.handle)
                            }
                        } else if (state is ServerState.Disconnected || now >= candidate.deadline) {
                            val reason = (state as? ServerState.Disconnected)?.reason?.kind ?: "handshake timed out"
                            Log.i(TAG, "Wi-Fi relay ${candidate.target.address} unavailable ($reason)")
                            Native.ctlStop(candidate.handle)
                            wifiProbe = null
                        }
                    }
                    if (now >= recoveryDeadline) stopWifiRecovery()
                    if (wifiRecovery != null && wifiProbe == null) {
                        val target = recovery.next()
                        if (target != null) {
                            Log.d(TAG, "Probing Wi-Fi relay ${target.address}")
                            val handle = open(settings.value, target.address, target.pin)
                            wifiProbe = WifiProbe(target, handle, minOf(now + WIFI_CONNECT_MS, recoveryDeadline))
                        } else if (!recovery.resolving) stopWifiRecovery()
                    }
                }

                synchronized(lock) {
                    if (worker !== owner) return
                    publish(if (wifiRecovery == null) wifiState else ServerState.Connecting, "Wi-Fi · $wifi")
                }
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "can't start the controller: ${e.message}")
            synchronized(lock) {
                if (worker === owner) {
                    stopLocked()
                    _server.value = ServerState.Disconnected(Problem("failed", e.message))
                }
            }
        } finally {
            probe?.let { Native.ctlStop(it.handle) }
            stopWifiRecovery()
        }
    }

    @Suppress("DEPRECATION") // Select the Wi-Fi network explicitly so the default VPN does not handle .local.
    private fun resolveWifi(host: String): FutureTask<List<String>> {
        val lookup = FutureTask {
            val network = connectivity.allNetworks.firstOrNull {
                connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            try {
                network?.getAllByName(host)?.filterIsInstance<Inet4Address>()?.mapNotNull { it.hostAddress }.orEmpty()
            } catch (e: UnknownHostException) {
                Log.d(TAG, "No Wi-Fi mDNS address for $host", e)
                emptyList()
            }
        }
        thread(name = "airhand-wifi-mdns", isDaemon = true) { lookup.run() }
        return lookup
    }

    internal fun observeRelay(connection: Connection, host: String, peerIp: String, transport: MediaTransport) {
        val label = wifiHostLabel(host) ?: return
        synchronized(lock) {
            if (active != connection) return
            val config = settings.value
            val savedIp = config.server.trim().substringBeforeLast(':')
            if (!isWifiRelayIp(savedIp)) return
            val knownHost = wifiHostLabel(config.wifiHostName)
            if (knownHost == null) {
                // A relayed session can be on another PC. Learn a name only when the direct peer is this relay.
                if (peerIp != savedIp && peerIp != connection.usb?.address?.substringBeforeLast(':')) return
                settings.update { if (it.server == config.server && it.wifiHostName.isBlank()) it.copy(wifiHostName = label) else it }
            } else if (knownHost != label) return
            if (transport == MediaTransport.WIFI && isWifiRelayIp(peerIp)) {
                observedWifi = config.server.trim() to peerIp
            }
        }
    }

    private fun event(h: Long, timeoutMs: Int): JSONObject? =
        Native.ctlPollEvent(h, timeoutMs)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun switchTo(owner: Thread, next: Long, usb: UsbRelay.Peer?): Boolean = synchronized(lock) {
        if (worker !== owner) {
            Native.ctlStop(next)
            return false
        }
        replaceHandle(Connection(next, usb))
        if (usb == null) {
            _route.value = null
            _server.value = ServerState.Connecting
        } else {
            publish(ServerState.Connected, "USB · ${usb.address}")
        }
        true
    }

    private fun publish(state: ServerState, connection: String) {
        val next = connection.takeIf { state == ServerState.Connected }
        if (next != null && next != _route.value) Log.i(TAG, "Relay connected via $next")
        _route.value = next
        _server.value = state
    }

    /** 当前的句柄，没有连接（例如设置不对）时为 0。会话的命令见 [Commands] */
    fun handle(): Long = active.handle

    internal fun connection(): Connection = active

    internal fun mediaTransport(connection: Connection, peerIp: String, localIp: String?): MediaTransport? {
        return try {
            val peer = InetAddress.getByName(peerIp)
            val local = when {
                localIp != null -> InetAddress.getByName(localIp)
                connection.usb != null && peer is java.net.Inet4Address && connection.usb.source.contains(peer) ->
                    connection.usb.source.ip
                else -> DatagramSocket().use { socket ->
                    socket.connect(peer, 4433)
                    socket.localAddress
                }
            }
            val iface = NetworkInterface.getByInetAddress(local)?.name ?: return null
            if (iface.matches(UsbRelay.USB_INTERFACE)) return MediaTransport.USB
            @Suppress("DEPRECATION")
            val wifi = connectivity.allNetworks.any { network ->
                connectivity.getLinkProperties(network)?.interfaceName == iface &&
                    connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            if (wifi) MediaTransport.WIFI else null
        } catch (e: IOException) {
            Log.d(TAG, "Cannot determine the media interface for $peerIp", e)
            null
        }
    }

    companion object {
        private const val TAG = "airhand"
        private const val IDLE_STOP_MS = 60_000L
        private const val USB_CHECK_MS = 1_000L
        private const val USB_CONNECT_MS = 3_000L
        private const val USB_RETRY_MS = 2_000L
        private const val WIFI_CONNECT_MS = 3_000L
        private const val WIFI_RECOVERY_MS = 8_000L

        fun osName(): String = "Android ${Build.VERSION.RELEASE}"
    }
}
