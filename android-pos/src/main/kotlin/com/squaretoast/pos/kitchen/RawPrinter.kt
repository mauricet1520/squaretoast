package com.squaretoast.pos.kitchen

import java.io.Closeable
import java.io.IOException

/*
 * K7b (docs/plans/kds-ops.md §10.9): raw ESC/POS bytes to a LAN printer on TCP 9100. Socket opening is behind
 * [PrinterSockets] so tests use a fake; only local-network addresses are ever dialled.
 */

interface PrinterConnection : Closeable {
    fun write(bytes: ByteArray)
}

fun interface PrinterSockets {
    fun connect(host: String, port: Int, timeoutMs: Int): PrinterConnection
}

class PrinterOffline(val printer: String, cause: Throwable?) : IOException("printer $printer is offline", cause)

class RawPrinter(private val sockets: PrinterSockets, private val sleep: (Long) -> Unit = Thread::sleep) {

    /** Sends [bytes] once; up to [RETRIES] more tries a second apart, then [PrinterOffline]. */
    fun send(printer: String, host: String, port: Int, bytes: ByteArray) {
        require(LanAddress.isLocal(host)) { "printer $printer is not on the local network" }
        require(port in 1..65535) { "bad port $port" }
        var last: IOException? = null
        for (attempt in 0..RETRIES) {
            if (attempt > 0) sleep(BACKOFF_MS)
            val connection = try {
                sockets.connect(host, port, CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                last = e
                continue
            }
            try {
                connection.write(bytes)
            } catch (e: IOException) {
                closeQuietly(connection)
                last = e
                continue
            }
            closeQuietly(connection) // the ticket is out: a failed close must not print it again
            return
        }
        throw PrinterOffline(printer, last)
    }

    private fun closeQuietly(c: PrinterConnection) {
        try {
            c.close()
        } catch (_: IOException) {
            // nothing more to do with this socket
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 3_000
        const val RETRIES = 2
        const val BACKOFF_MS = 1_000L
    }
}

/** Literal private-network addresses only (no DNS): IPv4 10/8, 172.16/12, 192.168/16, 169.254/16; IPv6 fc00::/7, fe80::/10. */
object LanAddress {
    fun isLocal(host: String): Boolean = if (':' in host) ipv6(host.lowercase()) else ipv4(host)

    /** Four ASCII decimal parts, 0..255, no leading zeros (some resolvers read "010" as octal). */
    private fun ipv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' } || (p.length > 1 && p[0] == '0')) return false
        }
        val b = parts.map { it.toInt() }
        if (b.any { it > 255 }) return false
        return b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254)
    }

    /** Eight groups of 1-4 hex digits, or fewer with a single "::". */
    private fun ipv6(host: String): Boolean {
        val halves = host.split("::")
        if (halves.size > 2) return false
        val groups = halves.flatMap { if (it.isEmpty()) emptyList() else it.split(':') }
        if (groups.any { g -> g.isEmpty() || g.length > 4 || !g.all { it in '0'..'9' || it in 'a'..'f' } }) return false
        if (if (halves.size == 1) groups.size != 8 else groups.size > 7) return false
        val v = if (halves[0].isEmpty()) 0 else groups[0].toInt(16)
        return (v and 0xfe00) == 0xfc00 || (v and 0xffc0) == 0xfe80
    }
}
