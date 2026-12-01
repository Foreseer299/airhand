package app.airhand.android.controller

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import app.airhand.android.AirhandApp
import app.airhand.android.core.MediaTransport
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class SessionDiagnostics(private val app: AirhandApp, private val session: RemoteSession) {
    private val started = System.currentTimeMillis()
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "airhand-session-diagnostics").apply { isDaemon = true }
    }.apply { setContinueExistingPeriodicTasksAfterShutdownPolicy(false) }
    private val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private var output: BufferedWriter? = null
    private var ioFailed = false
    private var previousCpu: Pair<Long, Long>? = null
    private var cpuReadable = true
    @Volatile private var cpuUsage: Double? = null
    @Volatile private var screen: List<Int>? = null
    @Volatile private var video: List<Float>? = null
    @Volatile private var hud: List<Float>? = null
    @Volatile private var suspended = false
    @Volatile private var vpnStateKnown = false
    @Volatile private var alwaysOn: String? = null
    @Volatile private var lockdown: Boolean? = null

    fun start() {
        event("session_start")
        worker.scheduleAtFixedRate({
            if (app.settings.value.diagnosticLogs) {
                sampleCpu()
                write("sample", null)
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    @Synchronized
    fun finish() {
        event("session_end")
        worker.execute { output?.close() }
        worker.shutdown()
    }

    @Synchronized
    fun event(name: String, detail: String? = null) {
        if (!app.settings.value.diagnosticLogs || worker.isShutdown) return
        val record = record(name, detail)
        worker.execute { append(record) }
    }

    fun vpnEvent(name: String, detail: String?) {
        Log.i("airhand", "$name: $detail")
        if (name == "vpn_paused" || name == "vpn_restored") {
            val fields = checkNotNull(detail).split('\t')
            suspended = name == "vpn_paused"
            alwaysOn = fields[1].takeUnless { it == "null" }
            lockdown = fields[2] == "1"
            vpnStateKnown = true
        }
        event(name, detail)
    }

    fun screenSize(w: Int, h: Int) {
        val size = listOf(w, h)
        if (size == screen) return
        screen = size
        event("screen_size")
    }

    fun videoRect(rect: List<Float>?) {
        if (rect == video) return
        video = rect
        event("video_layout")
    }

    fun hudRect(rect: List<Float>?) {
        if (rect == hud) return
        hud = rect
        event("hud_layout")
    }

    private fun write(name: String, detail: String?) = append(record(name, detail))

    private fun record(name: String, detail: String?): JSONObject {
        val settings = app.settings.value
        val stats = session.stats.value
        val videoSize = session.videoSize.value
        val usb = app.controller.usbStatus
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1)?.takeIf { it > 0 }
        return JSONObject().apply {
            field("ts", System.currentTimeMillis())
            field("event", name)
            field("phase", session.phase.value.javaClass.simpleName)
            if (detail != null) field("detail", detail)
            field("transport", when (stats?.transport) {
                MediaTransport.USB -> "USB"
                MediaTransport.WIFI -> "Wi-Fi"
                null -> null
            })
            field("path", stats?.let { if (it.direct) "direct" else "relay" })
            field("signalingTransport", app.controller.route.value?.substringBefore(" · "))
            field("peerIp", stats?.peerIp)
            field("localIp", stats?.localIp)
            field("rttMs", stats?.rttMs?.takeIf(Float::isFinite))
            field("jitterMs", stats?.jitterMs?.takeIf(Float::isFinite))
            field("decodeMs", session.decoderStats.value?.decodeMs?.takeIf(Float::isFinite))
            field("fps", stats?.fps?.takeIf(Float::isFinite))
            field("bitrateKbps", stats?.kbps?.takeIf(Float::isFinite))
            field("videoWidth", videoSize?.first)
            field("videoHeight", videoSize?.second)
            field("videoPositionSetting", if (settings.videoAtTop) "top" else "center")
            field("videoRect", video?.let(::JSONArray))
            field("screenSize", screen?.let(::JSONArray))
            field("hudPositionSetting", if (settings.statsAtBottom) "bottom" else "top")
            field("hudRect", hud?.let(::JSONArray))
            field("usbConnected", app.controller.usbConnected)
            field("usbTetherIf", usb?.first)
            field("usbPeerIp", usb?.second)
            field("vpnActive", app.controller.hasVpn())
            field("vpnSuspendedByApp", suspended)
            field("alwaysOnVpn", if (vpnStateKnown) alwaysOn else null)
            field("vpnLockdown", lockdown)
            field("batteryPct", if (level != null && scale != null) 100.0 * level / scale else null)
            field("batteryTempC", battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeUnless { it == Int.MIN_VALUE }?.div(10.0))
            field("cpuUsagePct", cpuUsage)
        }
    }

    private fun JSONObject.field(key: String, value: Any?) = put(key, value ?: JSONObject.NULL)

    private fun append(record: JSONObject) {
        if (ioFailed) return
        try {
            val writer = output ?: open().also { output = it }
            val millis = record.getLong("ts")
            record.put("ts", utc.format(Date(millis)))
            writer.appendLine(record.toString())
            writer.flush()
        } catch (e: IOException) {
            ioFailed = true
            Log.e("airhand", "Session diagnostics could not be written", e)
        }
    }

    private fun open(): BufferedWriter {
        val external = app.getExternalFilesDir(null) ?: throw IOException("External app storage unavailable")
        val dir = File(external, "diag")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create ${dir.path}")
        return File(dir, "session-$started.jsonl").bufferedWriter()
    }

    private fun sampleCpu() {
        try {
            val line = if (cpuReadable) File("/proc/stat").bufferedReader().use { it.readLine() }
                else app.rootVpn.readCpuCounters() ?: return
            val ticks = line.trim().split(Regex("\\s+")).drop(1).take(8).map(String::toLong)
            val current = (ticks[3] + ticks[4]) to ticks.sum()
            previousCpu?.let { previous ->
                val delta = current.second - previous.second
                if (delta > 0) cpuUsage = 100.0 * (1.0 - (current.first - previous.first).toDouble() / delta)
            }
            previousCpu = current
        } catch (e: IOException) {
            if (cpuReadable) {
                cpuReadable = false
                Log.i("airhand", "Direct CPU counters unavailable to app: ${e.message}")
            }
        }
    }
}
