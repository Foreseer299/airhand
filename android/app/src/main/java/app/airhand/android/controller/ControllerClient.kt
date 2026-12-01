package app.airhand.android.controller

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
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
import kotlin.concurrent.thread

/**
 * 控制端与中转服务器的连接（Rust 的 `ControllerService`）：应用在前台、或者有会话时保持连接，
 * 掉线后 Rust 那边自动重连。应用退到后台、也没有会话一段时间后断开，省电。
 */
class ControllerClient(private val settings: SettingsStore) {
    private val lock = Any()

    @Volatile
    private var handle = 0L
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

    private fun open(s: Settings, address: String, fingerprint: String): Long {
        val cfg = JSONObject()
            .put("server", address)
            .put("fingerprint", fingerprint)
            .put("trust", s.trustJson())
            .put("name", settings.deviceName())
            .put("os", osName())
            // 本机的端到端加密身份：配对过的电脑靠它认出本机
            .put("identity", settings.identity())
        return Native.ctlStart(cfg.toString())
    }

    private fun stopLocked() {
        worker = null
        replaceHandle(0L)
        _route.value = null
        _server.value = ServerState.Connecting
    }

    private fun replaceHandle(next: Long) {
        val previous = handle
        handle = next
        if (previous != 0L) Native.ctlStop(previous)
    }

    private fun pump(s: Settings) {
        val owner = Thread.currentThread()
        val wifi = s.server.trim()
        val port = wifi.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
        val usb = UsbRelay()
        var currentUsb: String? = null
        var lastPeer: String? = null
        var retryAt = 0L
        var checkAt = 0L
        try {
            while (worker === owner) {
                val now = SystemClock.elapsedRealtime()
                if (now >= checkAt) {
                    checkAt = now + USB_CHECK_MS
                    // A discovered address must present the same configured (or previously learned) certificate.
                    val pin = s.fingerprint.ifBlank { settings.value.learnedFp.orEmpty() }
                    val peer = port?.takeIf { pin.isNotBlank() }?.let(usb::address)?.takeUnless { it == wifi }
                    if (peer != lastPeer) retryAt = 0L
                    lastPeer = peer
                    if (currentUsb != null && currentUsb != peer) {
                        Log.i(TAG, "USB relay disconnected, returning to Wi-Fi $wifi")
                        currentUsb = null
                        if (!switchTo(owner, open(s, wifi, s.fingerprint), null)) return
                    }
                    if (currentUsb == null && peer != null && now >= retryAt && worker === owner) {
                        val candidate = open(s, peer, pin)
                        if (checkUsb(owner, candidate)) {
                            if (!switchTo(owner, candidate, "USB · $peer")) return
                            currentUsb = peer
                        } else {
                            Native.ctlStop(candidate)
                            retryAt = SystemClock.elapsedRealtime() + USB_RETRY_MS
                            Log.i(TAG, "USB relay $peer unavailable, using Wi-Fi $wifi")
                        }
                    }
                    if (handle == 0L && worker === owner) {
                        if (!switchTo(owner, open(s, wifi, s.fingerprint), null)) return
                    }
                }

                val h = handle
                val e = event(h, 250) ?: continue
                var usbLost = false
                synchronized(lock) {
                    if (worker !== owner) return
                    when (e.optString("type")) {
                        "server" -> {
                            val state = ServerState.parse(e.getJSONObject("state"))
                            usbLost = currentUsb != null && state is ServerState.Disconnected
                            if (!usbLost) publish(state, currentUsb?.let { "USB · $it" } ?: "Wi-Fi · $wifi")
                        }
                        "hostOnline" -> _hostOnline.tryEmit(e.optInt("code").toString())
                        "serverTrust" -> settings.learnTrust(e.optString("server"), e.optString("fp"))
                        "identity" -> settings.learnIdentity(e.optString("key"))
                    }
                }
                if (usbLost) {
                    Log.i(TAG, "USB relay $currentUsb lost, returning to Wi-Fi $wifi")
                    currentUsb = null
                    retryAt = SystemClock.elapsedRealtime() + USB_RETRY_MS
                    if (!switchTo(owner, open(s, wifi, s.fingerprint), null)) return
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
        }
    }

    private fun event(h: Long, timeoutMs: Int): JSONObject? =
        Native.ctlPollEvent(h, timeoutMs)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun checkUsb(owner: Thread, candidate: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + USB_CONNECT_MS
        while (worker === owner && SystemClock.elapsedRealtime() < deadline) {
            val e = event(candidate, 250) ?: continue
            if (e.optString("type") != "server") continue
            when (ServerState.parse(e.getJSONObject("state"))) {
                ServerState.Connected -> return true
                is ServerState.Disconnected -> return false
                ServerState.Connecting -> Unit
            }
        }
        return false
    }

    private fun switchTo(owner: Thread, next: Long, connectedRoute: String?): Boolean = synchronized(lock) {
        if (worker !== owner) {
            Native.ctlStop(next)
            return false
        }
        _server.value = ServerState.Connecting
        replaceHandle(next)
        if (connectedRoute == null) _route.value = null else publish(ServerState.Connected, connectedRoute)
        true
    }

    private fun publish(state: ServerState, connection: String) {
        val next = connection.takeIf { state == ServerState.Connected }
        if (next != null && next != _route.value) Log.i(TAG, "Relay connected via $next")
        _route.value = next
        _server.value = state
    }

    /** 当前的句柄，没有连接（例如设置不对）时为 0。会话的命令见 [Commands] */
    fun handle(): Long = handle

    companion object {
        private const val TAG = "airhand"
        private const val IDLE_STOP_MS = 60_000L
        private const val USB_CHECK_MS = 2_000L
        private const val USB_CONNECT_MS = 1_500L
        private const val USB_RETRY_MS = 15_000L

        fun osName(): String = "Android ${Build.VERSION.RELEASE}"
    }
}
