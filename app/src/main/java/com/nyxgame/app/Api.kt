package com.nyxgame.app

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Talks to backend/api.php on the host. Change BASE to your own HTTPS address. */
object Api {
    const val BASE = "https://ezzgame.ir/nyx/api.php"
    private const val PREFS = "nyx_account"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun token(c: Context): String = prefs(c).getString("token", "") ?: ""
    fun hasToken(c: Context) = token(c).isNotEmpty()
    private fun device(c: Context): String =
        Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    fun post(c: Context, action: String, extra: JSONObject = JSONObject()): JSONObject {
        val body = JSONObject(extra.toString()).put("action", action).put("device", device(c)).put("token", token(c))
        val conn = (URL(BASE).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 8000; readTimeout = 10000; doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = try { JSONObject(text) } catch (_: Exception) { JSONObject().put("ok", false).put("error", "پاسخ سرور نامعتبر است") }
            // a 401/403 means the saved session is no longer valid
            if (json.optBoolean("auth", true) == false) clear(c)
            json
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("net", true).put("error", "اتصال به سرور برقرار نشد؛ اینترنت را بررسی کنید")
        } finally { conn.disconnect() }
    }

    fun login(c: Context, user: String, pass: String): JSONObject {
        val r = post(c, "login", JSONObject().put("username", user).put("password", pass))
        if (r.optBoolean("ok")) prefs(c).edit().putString("token", r.getString("token")).apply()
        return r
    }

    fun logout(c: Context) { try { post(c, "logout") } catch (_: Exception) { }; clear(c) }
    fun clear(c: Context) { prefs(c).edit().remove("token").remove("dns_cache").apply() }
}
