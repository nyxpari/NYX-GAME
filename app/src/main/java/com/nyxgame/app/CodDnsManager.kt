package com.nyxgame.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** Loads COD DNS entries from the repository root and verifies that the selected DNS server answers. */
object CodDnsManager {
    private const val CONFIG_URL = "https://raw.githubusercontent.com/nyxpari/NYX-GAME/main/cod-configs.json"
    private const val CONFIG_URL_CDN = "https://cdn.jsdelivr.net/gh/nyxpari/NYX-GAME@main/cod-configs.json"
    private const val CONFIG_URL_GH = "https://github.com/nyxpari/NYX-GAME/raw/main/cod-configs.json"

    /** GitHub first (also through mirrors and our host); if nothing answers: last downloaded copy, then the APK copy. */
    fun load(context: Context): JSONArray {
        val cache = File(context.filesDir, "cod-configs.cache.json")
        try {
            val body = fetchFirst(context)
            if (body != null) {
                val array = JSONArray(body)
                try { cache.writeText(body) } catch (_: Exception) { }
                return array
            }
        } catch (_: Exception) { }
        try { if (cache.exists()) return JSONArray(cache.readText()) } catch (_: Exception) { }
        return JSONArray(context.assets.open("cod-configs.json").bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    /** All addresses are tried at the same time; the answer of the highest-priority one that works wins. */
    private fun fetchFirst(context: Context): String? {
        val sources: List<() -> String?> = listOf(
            { download(CONFIG_URL) },
            { download(CONFIG_URL_CDN) },
            { download(CONFIG_URL_GH) },
            { hostCod(context) }
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(sources.size)
        try {
            val futures = sources.map { source ->
                pool.submit(java.util.concurrent.Callable<String?> {
                    try { source()?.takeIf { JSONArray(it).length() > 0 } } catch (_: Exception) { null }
                })
            }
            val start = System.currentTimeMillis()
            for ((index, future) in futures.withIndex()) {
                val limit = if (index == 0) 5000L else 13000L
                val wait = maxOf(200L, start + limit - System.currentTimeMillis())
                val result = try { future.get(wait, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                if (result != null) return result
            }
            return null
        } finally { pool.shutdownNow() }
    }

    /** Copy kept by our host (it downloads the same GitHub file, or serves one pasted in the panel). */
    private fun hostCod(context: Context): String? {
        val r = Api.post(context, "cod")
        return if (r.optBoolean("ok")) r.optString("json").takeIf { it.isNotBlank() } else null
    }

    private fun download(address: String): String {
        val connection = java.net.URL(address).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 7000
        connection.readTimeout = 9000
        connection.setRequestProperty("Cache-Control", "no-cache")
        try {
            if (connection.responseCode !in 200..299) throw IllegalStateException("HTTP ${connection.responseCode}")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { connection.disconnect() }
    }

    /** A complete wg-quick config (with [Peer] and Endpoint) gets a real WireGuard tunnel; otherwise DNS only. */
    fun wireGuardConfig(item: JSONObject): String? {
        val config = item.optString("config", "")
        val hasEndpoint = Regex("^\\s*Endpoint\\s*=", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)).containsMatchIn(config)
        return if (config.contains("[Peer]", true) && hasEndpoint) config else null
    }

    /** Accepts a DNS field or extracts DNS= from a wg-quick [Interface] section. */
    fun dnsServers(item: JSONObject): List<String> {
        val values = ArrayList<String>()
        val direct = item.optString("dns", "")
        if (direct.isNotBlank()) values.addAll(direct.split(',', ' ', '\n', '\r').filter { it.isNotBlank() })
        val config = item.optString("config", "")
        val inInterface = config.lineSequence().takeWhile { !it.trim().equals("[Peer]", true) }
        inInterface.forEach { line ->
            val match = Regex("^\\s*DNS\\s*=\\s*(.+)$", RegexOption.IGNORE_CASE).find(line)
            if (match != null) values.addAll(match.groupValues[1].split(',', ' ').filter { it.isNotBlank() })
        }
        return values.map { it.trim() }.distinct()
    }

    fun testDns(server: String): Long {
        val address = InetAddress.getByName(server)
        val id = (System.nanoTime() and 0xffff).toInt()
        val query = buildQuery(id, "example.com")
        DatagramSocket().use { socket ->
            socket.soTimeout = 3500
            socket.connect(InetSocketAddress(address, 53))
            val request = DatagramPacket(query, query.size, address, 53)
            val start = System.nanoTime()
            socket.send(request)
            val buffer = ByteArray(1500)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            if (response.length < 12) throw IllegalStateException("پاسخ DNS نامعتبر است")
            val responseId = ((buffer[0].toInt() and 0xff) shl 8) or (buffer[1].toInt() and 0xff)
            val flags = ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
            if (responseId != id || (flags and 0x8000) == 0 || (flags and 0x000f) != 0)
                throw IllegalStateException("DNS پاسخ معتبر نداد")
            return elapsed
        }
    }

    private fun buildQuery(id: Int, host: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id shr 8) and 0xff); out.write(id and 0xff)
        out.write(byteArrayOf(1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        host.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size); out.write(bytes)
        }
        out.write(0); out.write(byteArrayOf(0, 1, 0, 1))
        return out.toByteArray()
    }
}
