package com.nyxgame.app

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/** Measures through the local Xray SOCKS inbound when connected, otherwise directly. */
object SpeedTest {
    fun run(viaVpn: Boolean): JSONObject {
        val proxy = if (viaVpn) Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", GameServerProbe.SOCKS_PORT)) else Proxy.NO_PROXY
        fun open(path: String) = (URL("https://speed.cloudflare.com/$path").openConnection(proxy) as HttpURLConnection)
            .apply { connectTimeout = 8000; readTimeout = 8000 }

        val ping = (1..3).minOf {
            val start = System.nanoTime()
            open("__down?bytes=0").inputStream.use { it.readBytes() }
            (System.nanoTime() - start) / 1_000_000
        }

        val buffer = ByteArray(32768)
        var received = 0L
        var start = System.nanoTime()
        open("__down?bytes=10000000").inputStream.use { input ->
            while (System.nanoTime() - start < 8_000_000_000L) {
                val n = input.read(buffer)
                if (n < 0) break
                received += n
            }
        }
        val down = received * 8000.0 / (System.nanoTime() - start)

        val data = ByteArray(1_000_000)
        start = System.nanoTime()
        val upload = open("__up").apply { requestMethod = "POST"; doOutput = true; setFixedLengthStreamingMode(data.size) }
        upload.outputStream.use { it.write(data) }
        check(upload.responseCode in 200..299)
        val up = data.size * 8000.0 / (System.nanoTime() - start)

        return JSONObject().put("ping", ping).put("down", down).put("up", up)
    }
}
