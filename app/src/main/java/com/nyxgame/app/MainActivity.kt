package com.nyxgame.app

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val job = AtomicInteger()
    @Volatile private var state = "off"

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GameServerRepository.schedule(this)
        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.addJavascriptInterface(Bridge(), "NyxAndroid")
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    inner class Bridge {
        @JavascriptInterface fun installedGames(): String {
            val out = JSONArray()
            games().forEach { app ->
                val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                val icon = app.loadIcon(packageManager)
                icon.setBounds(0, 0, 96, 96)
                icon.draw(Canvas(bitmap))
                val png = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
                out.put(JSONObject().put("name", app.loadLabel(packageManager).toString())
                    .put("icon", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)))
            }
            return out.toString()
        }

        @JavascriptInterface fun toggle() {
            runOnUiThread {
                if (state == "busy" || state == "on") disconnect()
                else {
                    val permission = VpnService.prepare(this@MainActivity)
                    if (permission != null) startActivityForResult(permission, REQ_VPN) else connect()
                }
            }
        }

        // Restores the button state when the app is reopened while the tunnel is still running.
        @JavascriptInterface fun ready() {
            Thread {
                if (state == "off" && GameServerProbe.awaitAndVerify(this@MainActivity, 1000)) state = "on"
                show(state)
            }.start()
        }

        @JavascriptInterface fun speedTest() {
            Thread {
                val result = try { SpeedTest.run(state == "on") }
                    catch (_: Exception) { JSONObject().put("error", true) }
                js("nyxSpeed($result)")
            }.start()
        }

        @JavascriptInterface fun codConfigs() {
            Thread {
                try {
                    val configs = CodDnsManager.load()
                    js("nyxCodConfigs(${JSONObject.quote(configs.toString())})")
                } catch (e: Exception) {
                    js("nyxCodLoadError(${JSONObject.quote(e.message ?: "دریافت کانفیگ ناموفق بود")})")
                }
            }.start()
        }

        @JavascriptInterface fun testCodDns(index: Int) {
            Thread {
                try {
                    val configs = CodDnsManager.load()
                    if (index < 0 || index >= configs.length()) throw IllegalArgumentException("کانفیگ پیدا نشد")
                    val item = configs.getJSONObject(index)
                    val servers = CodDnsManager.dnsServers(item)
                    if (servers.isEmpty()) throw IllegalArgumentException("DNS در کانفیگ وجود ندارد")
                    var lastError: Exception? = null
                    for (server in servers) {
                        try {
                            val ping = CodDnsManager.testDns(server)
                            val result = JSONObject().put("ok", true).put("dns", server).put("ping", ping)
                            js("nyxCodResult($index,${result})")
                            return@Thread
                        } catch (e: Exception) { lastError = e }
                    }
                    throw lastError ?: IllegalStateException("DNS پاسخگو نیست")
                } catch (e: Exception) {
                    val result = JSONObject().put("ok", false).put("error", e.message ?: "تست ناموفق بود")
                    js("nyxCodResult($index,${result})")
                }
            }.start()
        }
    }

    private fun games(): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val known = listOf("com.tencent.ig", "com.pubg.", "com.activision.callofduty", "com.dts.freefire",
            "com.mobile.legends", "com.epicgames.fortnite", "jp.konami.pesam", "com.supercell.",
            "com.garena.game", "com.proxima.dfm", "com.roblox.client", "com.miHoYo.")
        @Suppress("DEPRECATION")
        return packageManager.queryIntentActivities(intent, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { app ->
                app.packageName != packageName && (
                    (Build.VERSION.SDK_INT >= 26 && app.category == ApplicationInfo.CATEGORY_GAME) ||
                    app.flags and ApplicationInfo.FLAG_IS_GAME != 0 ||
                    known.any { app.packageName.startsWith(it) })
            }
    }

    private fun connect() {
        val id = job.incrementAndGet()
        show("busy")
        Thread {
            try {
                val packages = ArrayList(games().map { it.packageName })
                if (packages.isEmpty()) { show("nogame"); return@Thread }
                try { GameServerRepository.sync(this) } catch (_: Exception) { }
                for (server in fastest(JSONArray(GameServerRepository.cachedJson(this)))) {
                    try {
                        val config = V2RayUriParser.toXrayJson(server.getString("uri"))
                        synchronized(job) {
                            if (id != job.get()) return@Thread
                            XrayVpnService.start(this, config, packages)
                        }
                        Thread.sleep(400)
                        val works = GameServerProbe.awaitAndVerify(this, 6000)
                        if (id != job.get()) return@Thread
                        if (works) { show("on"); return@Thread }
                    } catch (_: Exception) { }
                    synchronized(job) { if (id == job.get()) XrayVpnService.stop(this) }
                    Thread.sleep(500)
                }
                if (id == job.get()) show("fail")
            } catch (_: Exception) { if (id == job.get()) show("fail") }
        }.start()
    }

    /** Parallel TCP check so that dead servers are skipped before the slow tunnel test. */
    private fun fastest(all: JSONArray): List<JSONObject> {
        val candidates = (0 until all.length()).map { all.getJSONObject(it) }.shuffled().take(150)
        val pool = Executors.newFixedThreadPool(30)
        try {
            val tasks = candidates.map { server ->
                Callable {
                    val start = System.currentTimeMillis()
                    Socket().use { it.connect(InetSocketAddress(server.getString("host"), server.getInt("port")), 2000) }
                    Pair(System.currentTimeMillis() - start, server)
                }
            }
            return pool.invokeAll(tasks, 12, TimeUnit.SECONDS)
                .mapNotNull { future -> try { future.get() } catch (_: Exception) { null } }
                .sortedBy { it.first }.take(25).map { it.second }
        } finally { pool.shutdownNow() }
    }

    private fun disconnect() {
        synchronized(job) {
            job.incrementAndGet()
            XrayVpnService.stop(this)
        }
        show("off")
    }

    private fun show(value: String) {
        state = value
        js("nyxState('$value')")
    }

    private fun js(code: String) {
        if (::webView.isInitialized) webView.post { webView.evaluateJavascript(code, null) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) { if (resultCode == RESULT_OK) connect() else show("denied") }
    }

    companion object { private const val REQ_VPN = 701 }
}
