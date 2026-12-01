package com.squaretoast.pos.kitchen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/** K7b (docs/plans/kds-ops.md §10.9): raw TCP 9100 printing, against a fake socket. */
class RawPrinterTest {

    private class FakeConnection(private val failWrite: Boolean) : PrinterConnection {
        val written = ByteArrayOutputStream()
        var closed = false
        override fun write(bytes: ByteArray) {
            if (failWrite) throw IOException("broken pipe")
            written.write(bytes)
        }
        override fun close() { closed = true }
    }

    /** Fails the first [refusals] connects, then hands out connections; the [badWrites] first of those fail to write. */
    private class FakeSockets(private val refusals: Int, private val badWrites: Int = 0) : PrinterSockets {
        val calls = mutableListOf<Triple<String, Int, Int>>()
        val connections = mutableListOf<FakeConnection>()
        override fun connect(host: String, port: Int, timeoutMs: Int): PrinterConnection {
            calls += Triple(host, port, timeoutMs)
            if (calls.size <= refusals) throw IOException("connection refused")
            return FakeConnection(connections.size < badWrites).also { connections += it }
        }
    }

    private val sleeps = mutableListOf<Long>()
    private val bytes = byteArrayOf(0x1B, 0x40, 0x41, 0x0A)

    @Test
    fun `sends the bytes once to port 9100 with a 3 s connect timeout, then closes`() {
        val sockets = FakeSockets(refusals = 0)
        RawPrinter(sockets, sleeps::add).send("Grill", "192.168.1.50", 9100, bytes)
        assertEquals(listOf(Triple("192.168.1.50", 9100, 3_000)), sockets.calls)
        assertArrayEquals(bytes, sockets.connections.single().written.toByteArray())
        assertTrue(sockets.connections.single().closed)
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun `retries twice, a second apart, and succeeds`() {
        val sockets = FakeSockets(refusals = 2)
        RawPrinter(sockets, sleeps::add).send("Grill", "10.0.0.7", 9100, bytes)
        assertEquals(3, sockets.calls.size)
        assertEquals(listOf(1_000L, 1_000L), sleeps)
    }

    @Test
    fun `gives up after three tries with the printer's name`() {
        val sockets = FakeSockets(refusals = 99)
        try {
            RawPrinter(sockets, sleeps::add).send("Grill", "10.0.0.7", 9100, bytes)
            throw AssertionError("expected PrinterOffline")
        } catch (e: PrinterOffline) {
            assertEquals("Grill", e.printer)
        }
        assertEquals(3, sockets.calls.size)
    }

    @Test
    fun `a failed write closes that connection and counts as a try`() {
        val sockets = FakeSockets(refusals = 0, badWrites = 1)
        RawPrinter(sockets, sleeps::add).send("Grill", "10.0.0.7", 9100, bytes)
        assertEquals(2, sockets.calls.size)
        assertTrue(sockets.connections[0].closed)
        assertArrayEquals(bytes, sockets.connections[1].written.toByteArray())
    }

    @Test
    fun `never connects to an address outside the local network`() {
        val sockets = FakeSockets(refusals = 0)
        for (host in listOf("8.8.8.8", "printer.example.com", "127.0.0.1")) {
            try {
                RawPrinter(sockets, sleeps::add).send("Grill", host, 9100, bytes)
                throw AssertionError("expected refusal for $host")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
        assertEquals(0, sockets.calls.size)
    }

    @Test
    fun `a close that fails after a good write does not print the ticket twice`() {
        var connects = 0
        val sockets = PrinterSockets { _, _, _ ->
            connects++
            object : PrinterConnection {
                override fun write(bytes: ByteArray) {}
                override fun close() = throw IOException("reset on close")
            }
        }
        RawPrinter(sockets, sleeps::add).send("Grill", "10.0.0.7", 9100, bytes)
        assertEquals(1, connects)
    }

    @Test
    fun `only plain ASCII digits without leading zeros count as an address`() {
        for (host in listOf("１０.0.0.1", "010.0.0.1", "10.00.0.1", "192.168.01.5", "fc00:::")) {
            assertFalse(host, LanAddress.isLocal(host))
        }
        assertTrue(LanAddress.isLocal("10.0.0.0"))
        assertTrue(LanAddress.isLocal("fd12:3456::1"))
    }

    @Test
    fun `local network addresses`() {
        for (host in listOf("10.0.0.5", "172.16.0.1", "172.31.255.255", "192.168.1.50", "169.254.1.1", "fe80::1", "FD00::5")) {
            assertTrue(host, LanAddress.isLocal(host))
        }
        for (host in listOf("172.32.0.1", "172.15.0.1", "8.8.8.8", "127.0.0.1", "10.0.0.256", "10.0.0", "0.0.0.0",
                "2001:db8::1", "printer.local", "", "192.168.1.50:9100")) {
            assertFalse(host, LanAddress.isLocal(host))
        }
    }
}
