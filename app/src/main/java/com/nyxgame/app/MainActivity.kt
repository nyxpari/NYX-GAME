package com.nyxgame.app

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var wireGuard: WireGuardEngine
    private var pendingWgConfig: String? = null
    private var pendingXrayConfig: String? = null
    private var selectedPackages = arrayListOf<String>()
    private var pendingServerScan = false

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wireGuard = WireGuardEngine(this)
        GameServerRepository.schedule(this)
        Thread {
            try {
                if (JSONArray(GameServerRepository.cachedJson(this)).length() == 0) GameServerRepository.sync(this)
                publishServers()
            } catch (_: Exception) { }
        }.start()
        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.addJavascriptInterface(NyxBridge(), "NyxAndroid")
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    inner class NyxBridge {
        @JavascriptInterface fun installedApps(): String {
            val out = JSONArray()
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .distinctBy { it.activityInfo.packageName }
                .filter { it.activityInfo.packageName != packageName }
                .forEach {
                    val item = JSONObject()
                    item.put("name", it.loadLabel(packageManager).toString())
                    item.put("package", it.activityInfo.packageName)
                    out.put(item)
                }
            return out.toString()
        }

        @JavascriptInterface fun connectWireGuard(config: String) {
            runOnUiThread {
                pendingWgConfig = config
                val permission = VpnService.prepare(this@MainActivity)
                if (permission != null) startActivityForResult(permission, REQ_VPN)
                else connectPendingWireGuard()
            }
        }

        @JavascriptInterface fun connectXray(config: String, packagesJson: String) {
            runOnUiThread {
                try {
                    val arr = JSONArray(packagesJson)
                    selectedPackages = arrayListOf()
                    for (i in 0 until arr.length()) selectedPackages.add(arr.getString(i))
                    pendingXrayConfig = config
                    val permission = VpnService.prepare(this@MainActivity)
                    if (permission != null) startActivityForResult(permission, REQ_VPN)
                    else connectPendingXray()
                } catch (e: Exception) { report("خطا: ${e.message}") }
            }
        }

        @JavascriptInterface fun disconnect() {
            runOnUiThread {
                try { wireGuard.disconnect() } catch (_: Exception) {}
                XrayVpnService.stop(this@MainActivity)
                report("درخواست قطع اتصال ارسال شد")
            }
        }

        @JavascriptInterface fun gameServersJson(): String = GameServerRepository.cachedJson(this@MainActivity)

        @JavascriptInterface fun refreshGameServers() {
            Thread {
                try {
                    val result = GameServerRepository.sync(this@MainActivity)
                    report(if (result.changed) "منابع به‌روزرسانی شد؛ ${result.serverCount} کانفیگ دریافت شد" else "منابع تغییری نکرده‌اند؛ ${result.serverCount} کانفیگ ذخیره است")
                    publishServers()
                } catch (e: Exception) { report("خطا در دریافت منابع: ${e.message}") }
            }.start()
        }

        @JavascriptInterface fun scanGameServers(packagesJson: String) {
            runOnUiThread {
                try {
                    val arr = JSONArray(packagesJson)
                    selectedPackages = arrayListOf()
                    for (i in 0 until arr.length()) selectedPackages.add(arr.getString(i))
                    if (selectedPackages.isEmpty()) { report("ابتدا حداقل یک بازی را انتخاب کن"); return@runOnUiThread }
                    pendingServerScan = true
                    val permission = VpnService.prepare(this@MainActivity)
                    if (permission != null) startActivityForResult(permission, REQ_VPN)
                    else startPendingServerScan()
                } catch (e: Exception) { report("خطای بررسی سرورها: ${e.message}") }
            }
        }

        @JavascriptInterface fun status(): String = "WireGuard=${wireGuard.lastState}"
    }

    private fun connectPendingWireGuard() {
        val config = pendingWgConfig ?: return
        Thread {
            try {
                wireGuard.connect(config)
                report("WireGuard: تونل راه‌اندازی شد")
            } catch (e: Exception) {
                report("خطای WireGuard: ${e.message}")
            } finally { pendingWgConfig = null }
        }.start()
    }

    private fun connectPendingXray() {
        val config = pendingXrayConfig ?: return
        try {
            XrayVpnService.start(this, config, selectedPackages)
            report("درخواست راه‌اندازی Xray ارسال شد؛ نتیجه اتصال باید در تست دستگاه بررسی شود")
        } catch (e: Exception) { report("خطای Xray: ${e.message}") }
        finally { pendingXrayConfig = null }
    }

    private fun publishServers() {
        val json = GameServerRepository.cachedJson(this)
        if (::webView.isInitialized) webView.post {
            webView.evaluateJavascript("window.nyxServers && window.nyxServers(${JSONObject.quote(json)})", null)
        }
    }

    private fun startPendingServerScan() {
        if (!pendingServerScan) return
        pendingServerScan = false
        Thread {
            try {
                report("در حال دریافت آخرین نسخه منابع سرور...")
                val sync = GameServerRepository.sync(this)
                val current = JSONArray(GameServerRepository.cachedJson(this))
                if (current.length() == 0) { report("هیچ کانفیگی از منابع دریافت نشد"); publishServers(); return@Thread }
                try { wireGuard.disconnect() } catch (_: Exception) { }
                XrayVpnService.stop(this)
                try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
                var index = 0
                while (index < current.length()) {
                    val end = minOf(index + 30, current.length())
                    report("در حال بررسی دسته ${index / 30 + 1}؛ کانفیگ‌های ${index + 1} تا $end")
                    for (i in index until end) {
                        val item = current.getJSONObject(i)
                        val label = item.optString("name", item.optString("host"))
                        try {
                            val xrayJson = V2RayUriParser.toXrayJson(item.getString("uri"))
                            XrayVpnService.start(this, xrayJson, selectedPackages)
                            if (GameServerProbe.awaitAndVerify(this)) {
                                report("سرور قابل استفاده پیدا شد: $label؛ اتصال برای بازی‌های انتخاب‌شده برقرار شد")
                                publishServers()
                                return@Thread
                            }
                        } catch (_: Exception) { }
                        XrayVpnService.stop(this)
                        try { Thread.sleep(350) } catch (_: InterruptedException) { return@Thread }
                    }
                    index = end
                }
                report("هیچ سرور قابل استفاده‌ای در منابع فعلی پیدا نشد")
            } catch (e: Exception) { report("خطای بررسی دسته‌ها: ${e.message}") }
        }.start()
    }

    private fun report(message: String) {
        if (::webView.isInitialized) webView.post {
            val safe = JSONObject.quote(message)
            webView.evaluateJavascript("window.nyxStatus && window.nyxStatus($safe)", null)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                if (pendingWgConfig != null) connectPendingWireGuard()
                if (pendingXrayConfig != null) connectPendingXray()
                if (pendingServerScan) startPendingServerScan()
            } else { pendingServerScan = false; report("مجوز VPN تأیید نشد") }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    companion object { private const val REQ_VPN = 701 }
}
