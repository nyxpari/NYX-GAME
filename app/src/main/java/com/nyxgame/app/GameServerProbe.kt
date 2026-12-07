package com.nyxgame.app

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** End-to-end proxy probe through the local Xray SOCKS inbound, not a ping/port-only guess. */
object GameServerProbe {
    /** Private port: 10808 is the default of other V2Ray apps and would give a false "connected". */
    const val SOCKS_PORT = 42808

    /** One end-to-end attempt through our own Xray SOCKS inbound. */
    fun verifyOnce(): Boolean {
        for (host in listOf("connectivitycheck.gstatic.com", "www.cloudflare.com")) {
            try {
                verifyHttps(host, if (host == "www.cloudflare.com") "/cdn-cgi/trace" else "/generate_204")
                return true
            } catch (_: Exception) { }
        }
        return false
    }

    @Suppress("UNUSED_PARAMETER")
    fun awaitAndVerify(context: Context, timeoutMs: Long = 9000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (verifyOnce()) return true
            try { Thread.sleep(350) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    private fun verifyHttps(host: String, path: String) {
        val lines = httpsLines(host, path)
        val line = lines.firstOrNull() ?: error("No HTTP response")
        if (!line.contains(" 204 ") && !line.contains(" 200 ")) error("Unexpected HTTP status: $line")
    }

    /** HTTPS GET through our own Xray SOCKS inbound; returns the response lines (status line first). */
    private fun httpsLines(host: String, path: String): List<String> {
        val socket = Socket()
        socket.connect(java.net.InetSocketAddress("127.0.0.1", SOCKS_PORT), 1500)
        socket.soTimeout = 3500
        try {
            socksConnect(socket, host)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, 443, true) as SSLSocket
            tls.soTimeout = 3500
            tls.startHandshake()
            tls.outputStream.write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            tls.outputStream.flush()
            val lines = ArrayList<String>()
            val reader = BufferedReader(InputStreamReader(tls.inputStream, Charsets.US_ASCII))
            while (lines.size < 60) { lines.add(reader.readLine() ?: break) }
            tls.close()
            return lines
        } finally {
            try { socket.close() } catch (_: Exception) { }
        }
    }

    private fun socksConnect(socket: Socket, host: String) {
        val out: OutputStream = socket.getOutputStream()
        val input = socket.getInputStream()
        out.write(byteArrayOf(5, 1, 0))
        out.flush()
        val greeting = ByteArray(2)
        readFully(input, greeting)
        if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) error("SOCKS auth negotiation failed")
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        out.write(byteArrayOf(5, 1, 0, 3, hostBytes.size.toByte()))
        out.write(hostBytes)
        out.write(byteArrayOf(1, -69)) // port 443
        out.flush()
        val response = ByteArray(4)
        readFully(input, response)
        if (response[1].toInt() != 0) error("SOCKS CONNECT rejected")
        when (response[3].toInt() and 0xff) {
            1 -> skipFully(input, 4)
            3 -> { val len = input.read(); if (len < 0) error("SOCKS response ended"); skipFully(input, len) }
            4 -> skipFully(input, 16)
            else -> error("Invalid SOCKS address")
        }
        skipFully(input, 2)
    }

    /**
     * Round trip client -> Xray -> server -> target, measured as the time the server needs to open a
     * connection to a public host. Best of three, in ms; -1 when the tunnel does not answer.
     */
    fun ping(): Long {
        var best = Long.MAX_VALUE
        repeat(3) {
            try {
                val socket = Socket()
                socket.connect(java.net.InetSocketAddress("127.0.0.1", SOCKS_PORT), 1500)
                socket.soTimeout = 3500
                try {
                    val start = System.nanoTime()
                    socksConnect(socket, "www.cloudflare.com")
                    best = minOf(best, (System.nanoTime() - start) / 1_000_000)
                } finally { try { socket.close() } catch (_: Exception) { } }
            } catch (_: Exception) { }
        }
        return if (best == Long.MAX_VALUE) -1 else best
    }

    /** Exit IP and country as seen by the internet through the server, e.g. "DE · 1.2.3.4". */
    fun exitInfo(): String? = try {
        val lines = httpsLines("www.cloudflare.com", "/cdn-cgi/trace")
        val ip = lines.firstOrNull { it.startsWith("ip=") }?.removePrefix("ip=")
        val loc = lines.firstOrNull { it.startsWith("loc=") }?.removePrefix("loc=")
        if (ip == null) null else (if (loc != null) "$loc · $ip" else ip)
    } catch (_: Exception) { null }

    private fun readFully(input: java.io.InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) error("Unexpected end of SOCKS response")
            offset += count
        }
    }

    private fun skipFully(input: java.io.InputStream, count: Int) {
        var left = count
        while (left > 0) {
            val n = input.skip(left.toLong()).toInt()
            if (n <= 0) { if (input.read() < 0) error("Unexpected end of SOCKS response"); left-- }
            else left -= n
        }
    }
}
