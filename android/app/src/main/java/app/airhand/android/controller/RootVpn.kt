package app.airhand.android.controller

import android.content.Context
import android.annotation.SuppressLint
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

@SuppressLint("NewApi") // All process operations run exclusively on the verified Android SDK 37 firmware.
internal class RootVpn(private val context: Context) {
    private val supported = Build.FINGERPRINT == "Lenovo/TB522FU_PRC/TB522FU:17/CQ2A.260712.001/10.067.261026C:user/release-keys"
    private val journal = File(context.filesDir, "karing-vpn-lease")
    @Volatile var authenticated = false
        private set

    @Synchronized
    fun <T> withPausedVpn(enabled: Boolean, report: (String, String?) -> Unit, run: () -> T): T {
        if (!supported || !enabled) return run()
        recover(report)
        val process = start("pause", report) ?: return run()
        val output = process.inputStream.bufferedReader()
        try {
            val state = readStatus(process, output)
            authenticated = state == "inactive" || state?.startsWith("paused\t") == true
            if (state?.startsWith("paused\t") != true) {
                if (state != "inactive") report("vpn_pause_failed", state)
                end(process, output, report)
                return run()
            }
            report("vpn_paused", state)
            return run()
        } finally {
            if (process.isAlive) end(process, output, report)
        }
    }

    @Synchronized
    fun recover(report: (String, String?) -> Unit) {
        if (!supported || !journal.exists()) return
        val process = start("recover", report) ?: return
        end(process, process.inputStream.bufferedReader(), report)
    }

    private fun start(mode: String, report: (String, String?) -> Unit): Process? = try {
        val script = File(context.filesDir, "karing-vpn-lease.sh")
        context.assets.open(script.name).use { asset ->
            script.outputStream().use { asset.copyTo(it) }
        }
        ProcessBuilder("/system/bin/su", "-c", "sh '${script.path}' '${journal.path}' $mode")
            .redirectErrorStream(true).start()
    } catch (e: IOException) {
        report("vpn_root_unavailable", e.message)
        null
    }

    private fun readStatus(process: Process, output: BufferedReader): String? {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (process.isAlive && !output.ready() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50)
        }
        return if (output.ready() || !process.isAlive) output.readLine() else null
    }

    private fun end(process: Process, output: BufferedReader, report: (String, String?) -> Unit) {
        try {
            process.outputStream.close()
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroy()
                report("vpn_root_timeout", "VPN recovery journal retained")
                return
            }
            output.useLines { lines ->
                lines.forEach { line ->
                    val event = if (line.startsWith("restored\t")) "vpn_restored" else "vpn_root_status"
                    report(event, line)
                }
            }
        } catch (e: IOException) {
            Log.w("airhand", "Cannot read VPN lease result", e)
            report("vpn_root_status", e.message)
        }
    }

    fun readCpuCounters(): String? {
        if (!authenticated) return null
        val process = ProcessBuilder("/system/bin/su", "-c", "head -1 /proc/stat")
            .redirectErrorStream(true).start()
        return try {
            if (process.waitFor(400, TimeUnit.MILLISECONDS) && process.exitValue() == 0) {
                process.inputStream.bufferedReader().use { it.readLine() }
            } else null
        } finally {
            process.destroy()
        }
    }
}
