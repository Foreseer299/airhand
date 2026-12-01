package app.airhand.android.controller

import app.airhand.android.core.Problem
import app.airhand.android.core.ServerState
import app.airhand.android.data.Settings
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture

class WifiRecoveryTest {
    private val pin = "ab".repeat(32)
    private val saved = Settings(server = "10.129.205.199:4433", fingerprint = pin, wifiHostName = "DDS-DESKTOP")
    private val observed = "10.29.86.183"
    private val resolved = "10.29.86.184"
    private val mismatch = ServerState.Disconnected(Problem("certMismatch"))

    @Test fun `only non USB private IPv4 literals can be candidates`() {
        listOf(observed, "172.16.2.3", "172.31.8.10", "192.168.1.2").forEach {
            assertTrue(it, isWifiRelayIp(it))
        }
        listOf("10.223.53.227", "127.0.0.1", "169.254.1.1", "172.32.0.1", "100.64.0.1", "8.8.8.8",
            "10.29.86.256", "10.29.86", "10.29.86.018", "$observed:4433", "::ffff:$observed").forEach {
            assertFalse(it, isWifiRelayIp(it))
        }
    }

    @Test fun `a pinned connected event alone can promote the observed address`() {
        val recovery = requireNotNull(WifiRecovery.start(saved, observed) { error("mDNS was not needed") })
        val attempt = requireNotNull(recovery.next())
        assertEquals("$observed:4433", attempt.address)
        assertEquals(pin, attempt.pin)
        assertSame(saved, attempt.afterHandshake(saved, ServerState.Connecting))
        assertSame(saved, attempt.afterHandshake(saved, mismatch))
        val changedPin = saved.copy(fingerprint = "cd".repeat(32))
        assertSame(changedPin, attempt.afterHandshake(changedPin, ServerState.Connected))
        val changedServer = saved.copy(server = "192.168.1.4:4433")
        assertSame(changedServer, attempt.afterHandshake(changedServer, ServerState.Connected))
        val updated = attempt.afterHandshake(saved, ServerState.Connected)
        assertEquals(attempt.address, updated.server)
        assertEquals(pin, updated.learnedFp)
        assertEquals(saved.fingerprint, updated.fingerprint)
        assertEquals(saved.wifiHostName, updated.wifiHostName)
    }

    @Test fun `failed observation falls through to filtered mDNS and keeps old address on exhaustion`() {
        val lookup = CompletableFuture<List<String>>()
        val recovery = requireNotNull(WifiRecovery.start(saved, observed) { name ->
            assertEquals("dds-desktop.local", name)
            lookup
        })
        val first = requireNotNull(recovery.next())
        assertFalse(recovery.resolving)
        assertSame(saved, first.afterHandshake(saved, ServerState.Disconnected(Problem("serverTimeout"))))
        assertNull(recovery.next())
        assertTrue(recovery.resolving)
        assertNull(recovery.next())
        lookup.complete(listOf(observed, "10.129.205.199", "10.223.53.227", "127.0.0.1", resolved, resolved))
        val next = requireNotNull(recovery.next())
        assertEquals("$resolved:4433", next.address)
        assertEquals(pin, next.pin)
        assertSame(saved, next.afterHandshake(saved, mismatch))
        assertEquals("$resolved:4433", next.afterHandshake(saved, ServerState.Connected).server)
        assertNull(recovery.next())
        assertFalse(recovery.resolving)
    }

    @Test fun `mDNS can recover without an observation and moves an existing learned pin`() {
        val trusted = saved.copy(fingerprint = "", trustedServer = saved.server, trustedFp = pin)
        val recovery = requireNotNull(WifiRecovery.start(trusted, null) { CompletableFuture.completedFuture(listOf(resolved)) })
        assertNull(recovery.next())
        val attempt = requireNotNull(recovery.next())
        val updated = attempt.afterHandshake(trusted, ServerState.Connected)
        assertEquals("$resolved:4433", updated.trustedServer)
        assertEquals(pin, updated.learnedFp)
        assertEquals("", updated.fingerprint)
    }

    @Test fun `no fallback starts without a valid existing pin`() {
        for (config in listOf(saved.copy(fingerprint = ""), saved.copy(fingerprint = "::"),
            saved.copy(fingerprint = "", trustedServer = "10.29.0.1:4433", trustedFp = pin))) {
            assertNull(WifiRecovery.start(config, observed) { error("mDNS must not start without a pin") })
        }
    }
}
