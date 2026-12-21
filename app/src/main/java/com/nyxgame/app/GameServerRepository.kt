package com.nyxgame.app

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

object GameServerRepository {
    private const val PREFS = "nyx_game_servers"
    private const val KEY_SERVERS = "servers_json"
    private const val KEY_SOURCE_PREFIX = "source_"
    private const val HOST_SOURCE = "host:free"
    /** First our own host (reachable inside Iran), then GitHub and a CDN mirror of the same files. */
    private val sources = listOf(
        HOST_SOURCE,
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub1.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub3.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub5.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub9.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub14.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub15.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Sub17.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub1.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub3.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub5.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub9.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub14.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub15.txt",
        "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Sub17.txt"
    )

    data class SyncResult(val changed: Boolean, val serverCount: Int, val updatedSources: Int)

    fun schedule(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<GameServerRefreshWorker>(2, TimeUnit.HOURS)
            .setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "nyx-game-server-refresh-2h", ExistingPeriodicWorkPolicy.KEEP, request
        )
    }

    fun cachedJson(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SERVERS, "[]") ?: "[]"

    /** True when the list was refreshed recently, so connecting does not have to download it again. */
    fun isFresh(context: Context, maxAgeMs: Long): Boolean {
        val last = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last_sync", 0)
        return System.currentTimeMillis() - last < maxAgeMs
    }

    /** The server that worked last time is tried first on the next connect. */
    fun lastOk(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("last_ok", null)

    fun saveLastOk(context: Context, uri: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last_ok", uri).apply()
    }

    fun sync(context: Context): SyncResult {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var changed = false
        var updated = 0
        val editor = prefs.edit()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(sources.size)
        val bodies: List<String?> = try {
            pool.invokeAll(sources.map { source ->
                java.util.concurrent.Callable<String?> { try { download(context, source) } catch (_: Exception) { null } }
            }, 22, TimeUnit.SECONDS).map { try { it.get() } catch (_: Exception) { null } }
        } finally { pool.shutdownNow() }
        if (bodies.any { it != null }) editor.putLong("last_sync", System.currentTimeMillis())
        sources.indices.forEach { index ->
            val body = bodies[index]
            val oldBody = prefs.getString(KEY_SOURCE_PREFIX + index, null)
            if (body != null && body != oldBody) {
                editor.putString(KEY_SOURCE_PREFIX + index, body)
                changed = true
                updated++
            }
        }
        if (!changed) editor.apply()
        if (changed) {
            editor.apply()
            val lines = sources.indices.flatMap { index ->
                decodeSubscription(prefs.getString(KEY_SOURCE_PREFIX + index, null).orEmpty())
            }
            val servers = lines.mapNotNull { parseServer(it) }
                .distinctBy { it.optString("uri").substringBefore('#').trim() }
                .take(3000)
            val array = JSONArray()
            servers.forEach { array.put(it) }
            prefs.edit().putString(KEY_SERVERS, array.toString()).apply()
            return SyncResult(true, servers.size, updated)
        }
        val count = try { JSONArray(cachedJson(context)).length() } catch (_: Exception) { 0 }
        return SyncResult(false, count, 0)
    }

    /** The free list kept by the host panel (manual links + sources the host downloaded). */
    private fun hostFree(context: Context): String? {
        val r = Api.post(context, "free")
        val links = r.optJSONArray("links") ?: return null
        if (!r.optBoolean("ok") || links.length() == 0) return null
        return (0 until links.length()).joinToString("\n") { links.getString(it) }
    }

    private fun download(context: Context, address: String): String? {
        if (address == HOST_SOURCE) return hostFree(context)
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 7000
            readTimeout = 10000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "NYX-GAME-Android")
            setRequestProperty("Accept", "text/plain,*/*")
        }
        return try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) return null
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { connection.disconnect() }
    }

    private fun decodeSubscription(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        var content = raw.trim()
        if (!content.contains("://")) {
            try {
                val decoded = String(Base64.decode(content, Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.contains("://")) content = decoded
            } catch (_: Exception) { }
        }
        return content.lineSequence().map { it.trim() }.filter { line ->
            line.startsWith("vless://", true) || line.startsWith("vmess://", true) ||
                line.startsWith("trojan://", true) || line.startsWith("ss://", true)
        }.distinct().toList()
    }

    // Block body is required because the parser uses early returns for invalid entries.
    private fun parseServer(line: String): JSONObject? {
        return try {
            val parsedUri = Uri.parse(line)
            val scheme = parsedUri.scheme?.lowercase() ?: return null
            val host: String
            val port: Int
            if (scheme == "vmess") {
                val payload = line.substringAfter("vmess://").substringBefore('#')
                val decoded = String(Base64.decode(payload, Base64.DEFAULT), Charsets.UTF_8)
                val vmess = JSONObject(decoded)
                host = vmess.optString("add")
                port = vmess.optString("port").toInt()
            } else {
                host = parsedUri.host ?: return null
                port = parsedUri.port
            }
            if (host.isBlank() || port !in 1..65535) return null
            JSONObject().put("uri", line).put("protocol", scheme.uppercase())
                .put("host", host).put("port", port)
                .put("name", parsedUri.fragment?.takeIf { it.isNotBlank() } ?: "$scheme • $host")
        } catch (_: Exception) {
            null
        }
    }
}

class GameServerRefreshWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        GameServerRepository.sync(applicationContext)
        Result.success()
    } catch (_: Exception) { Result.retry() }
}
