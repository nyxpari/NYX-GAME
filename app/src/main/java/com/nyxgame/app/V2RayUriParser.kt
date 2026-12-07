package com.nyxgame.app

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Converts common V2Ray subscription URI schemes to a minimal Xray JSON outbound. */
object V2RayUriParser {
    fun toXrayJson(serverUri: String, socksPort: Int = GameServerProbe.SOCKS_PORT): String {
        val uri = Uri.parse(serverUri.trim())
        val scheme = uri.scheme?.lowercase() ?: error("پروتکل ناشناخته")
        val outbound = when (scheme) {
            "vless" -> vless(uri)
            "vmess" -> vmess(serverUri)
            "trojan" -> trojan(uri)
            "ss" -> shadowsocks(uri)
            else -> error("پروتکل پشتیبانی نمی‌شود: $scheme")
        }
        val inbound = JSONObject()
            .put("listen", "127.0.0.1")
            .put("port", socksPort)
            .put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "noauth").put("udp", true))
        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(outbound))
            .toString()
    }

    private fun vless(uri: Uri): JSONObject {
        val host = uri.host ?: error("آدرس VLESS نامعتبر است")
        val port = uri.port.takeIf { it > 0 } ?: error("پورت VLESS نامعتبر است")
        val id = uri.userInfo?.substringBefore(':') ?: error("UUID در VLESS وجود ندارد")
        val q = uri
        val network = q.getQueryParameter("type") ?: "tcp"
        val security = q.getQueryParameter("security") ?: "none"
        val user = JSONObject().put("id", id).put("encryption", q.getQueryParameter("encryption") ?: "none")
        q.getQueryParameter("flow")?.takeIf { it.isNotBlank() }?.let { user.put("flow", it) }
        val settings = JSONObject().put("vnext", JSONArray().put(
            JSONObject().put("address", host).put("port", port).put("users", JSONArray().put(user))
        ))
        val out = JSONObject().put("protocol", "vless").put("settings", settings)
        out.put("streamSettings", streamSettings(network, security, q.getQueryParameter("sni"),
            q.getQueryParameter("fp"), q.getQueryParameter("pbk"), q.getQueryParameter("sid"),
            q.getQueryParameter("path"), q.getQueryParameter("host"), q.getQueryParameter("serviceName")))
        return out
    }

    private fun vmess(raw: String): JSONObject {
        val payload = raw.substringAfter("vmess://").substringBefore('#')
        val json = JSONObject(String(Base64.decode(payload, Base64.DEFAULT), StandardCharsets.UTF_8))
        val host = json.optString("add")
        val port = json.optString("port").toInt()
        val user = JSONObject().put("id", json.optString("id"))
            .put("alterId", json.optInt("aid", 0)).put("security", json.optString("scy", "auto"))
        val settings = JSONObject().put("vnext", JSONArray().put(
            JSONObject().put("address", host).put("port", port).put("users", JSONArray().put(user))
        ))
        val security = if (json.optString("tls").equals("tls", true)) "tls" else "none"
        val out = JSONObject().put("protocol", "vmess").put("settings", settings)
        out.put("streamSettings", streamSettings(json.optString("net", "tcp"), security,
            json.optString("sni", json.optString("host")), null, null, null,
            json.optString("path"), json.optString("host"), json.optString("path")))
        return out
    }

    private fun trojan(uri: Uri): JSONObject {
        val host = uri.host ?: error("آدرس Trojan نامعتبر است")
        val port = uri.port.takeIf { it > 0 } ?: error("پورت Trojan نامعتبر است")
        val password = uri.userInfo?.substringBefore(':') ?: error("رمز Trojan وجود ندارد")
        val out = JSONObject().put("protocol", "trojan")
            .put("settings", JSONObject().put("servers", JSONArray().put(
                JSONObject().put("address", host).put("port", port).put("password", password)
            )))
        out.put("streamSettings", streamSettings(uri.getQueryParameter("type") ?: "tcp",
            uri.getQueryParameter("security") ?: "tls", uri.getQueryParameter("sni"),
            uri.getQueryParameter("fp"), null, null, uri.getQueryParameter("path"),
            uri.getQueryParameter("host"), uri.getQueryParameter("serviceName")))
        return out
    }

    private fun shadowsocks(uri: Uri): JSONObject {
        val host = uri.host ?: error("آدرس Shadowsocks نامعتبر است")
        val port = uri.port.takeIf { it > 0 } ?: error("پورت Shadowsocks نامعتبر است")
        val rawUser = uri.encodedAuthority?.substringBefore('@') ?: error("اطلاعات Shadowsocks وجود ندارد")
        val decoded = try { String(Base64.decode(rawUser, Base64.DEFAULT), StandardCharsets.UTF_8) }
            catch (_: Exception) { URLDecoder.decode(rawUser, "UTF-8") }
        val method = decoded.substringBefore(':')
        val password = decoded.substringAfter(':', "")
        if (method.isBlank() || password.isBlank()) error("روش رمزنگاری یا رمز Shadowsocks نامعتبر است")
        return JSONObject().put("protocol", "shadowsocks")
            .put("settings", JSONObject().put("servers", JSONArray().put(
                JSONObject().put("address", host).put("port", port).put("method", method).put("password", password)
            )))
    }

    private fun streamSettings(network: String, security: String, sni: String?, fp: String?,
                               publicKey: String?, shortId: String?, path: String?, host: String?, serviceName: String?): JSONObject {
        val stream = JSONObject().put("network", network).put("security", security)
        if (security == "tls") {
            val tls = JSONObject()
            sni?.takeIf { it.isNotBlank() }?.let { tls.put("serverName", it) }
            fp?.takeIf { it.isNotBlank() }?.let { tls.put("fingerprint", it) }
            stream.put("tlsSettings", tls)
        } else if (security == "reality") {
            val reality = JSONObject()
            sni?.takeIf { it.isNotBlank() }?.let { reality.put("serverName", it) }
            fp?.takeIf { it.isNotBlank() }?.let { reality.put("fingerprint", it) }
            publicKey?.takeIf { it.isNotBlank() }?.let { reality.put("publicKey", it) }
            shortId?.takeIf { it.isNotBlank() }?.let { reality.put("shortId", it) }
            stream.put("realitySettings", reality)
        }
        when (network) {
            "ws" -> {
                val headers = JSONObject()
                host?.takeIf { it.isNotBlank() }?.let { headers.put("Host", it) }
                stream.put("wsSettings", JSONObject().put("path", path ?: "/").put("headers", headers))
            }
            "grpc" -> stream.put("grpcSettings", JSONObject().put("serviceName", serviceName ?: path ?: ""))
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().put("path", path ?: "/").put("host", host ?: ""))
            "http" -> stream.put("httpSettings", JSONObject().put("path", path ?: "/").put("host", if (host.isNullOrBlank()) JSONArray() else JSONArray().put(host)))
        }
        return stream
    }
}
