package com.nyxgame.app

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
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
    @Volatile private var pendingCod = -1
    @Volatile private var wgState = "off"
    @Volatile private var pendingDns = -1
    @Volatile private var pendingWgServer = -9
    @Volatile private var dnsItems = JSONArray()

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
        /** Which pictures of the catalog are installed, plus other installed games (and Speedtest) with their own icon. */
        @JavascriptInterface fun installedGames(): String {
            val apps = launcherApps()
            val labels = apps.associate { it.packageName to it.loadLabel(packageManager).toString() }
            fun label(app: ApplicationInfo) = labels[app.packageName].orEmpty()
            fun inCatalog(app: ApplicationInfo) = GameCatalog.entries.any { GameCatalog.matches(it, app.packageName, label(app)) }

            val installed = JSONArray()
            GameCatalog.entries.forEach { entry ->
                if (apps.any { GameCatalog.matches(entry, it.packageName, label(it)) }) installed.put(entry.id)
            }
            val others = JSONArray()
            apps.filter { isGame(it, label(it)) && !inCatalog(it) }
                .sortedBy { if (GameCatalog.isSpeedtest(it.packageName)) 0 else 1 }
                .forEach { app ->
                    others.put(JSONObject().put("name", label(app)).put("icon", iconBase64(app))
                        .put("speedtest", GameCatalog.isSpeedtest(app.packageName)))
                }
            return JSONObject().put("installed", installed).put("others", others).toString()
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

        /**
         * Called when the page has loaded. The button may only be lit when OUR tunnel really runs:
         * the :xray service must be alive and the private SOCKS port must answer end to end.
         */
        @JavascriptInterface fun ready() {
            Thread {
                if (wgState == "off" && gamingWg && WireGuardEngine.isUp()) {
                    wgState = "on"
                    showWg("on")
                    js("nyxExpiry(${maxOf(0L, (wgExpiryAt - SystemClock.elapsedRealtime()) / 1000)})")
                    startWgWatchdog()
                }
                if (state == "off" && xrayServiceRunning()) {
                    if (GameServerProbe.awaitAndVerify(this@MainActivity, 2500)) {
                        state = "on"
                        startWatchdog()
                    } else {
                        XrayVpnService.stop(this@MainActivity)
                    }
                }
                show(state)
            }.start()
        }

        @JavascriptInterface fun toggleWg(server: Int) {
            runOnUiThread {
                if (wgState == "busy" || wgState == "on") {
                    job.incrementAndGet()
                    showWg("off")
                    Thread { stopWg() }.start()
                } else {
                    val permission = VpnService.prepare(this@MainActivity)
                    if (permission != null) { pendingWgServer = server; startActivityForResult(permission, REQ_VPN_WG) } else connectWg(server)
                }
            }
        }

        @JavascriptInterface fun openUrl(url: String) {
            if (!url.startsWith("https://")) return
            runOnUiThread { try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) { } }
        }

        /** Gaming DNS list kept on the host (admin panel). Falls back to the last downloaded copy. */
        @JavascriptInterface fun dnsList() {
            Thread {
                val prefs = getSharedPreferences("nyx_account", MODE_PRIVATE)
                val r = Api.post(this@MainActivity, "dns")
                if (r.optBoolean("auth", true) == false) { js("nyxNeedLogin()"); return@Thread }
                var list: JSONArray? = null
                if (r.optBoolean("ok") && r.optJSONArray("list") != null) {
                    list = r.getJSONArray("list")
                    prefs.edit().putString("dns_cache", list.toString()).apply()
                } else {
                    list = try { if (Api.hasToken(this@MainActivity)) JSONArray(prefs.getString("dns_cache", "[]") ?: "[]") else null } catch (_: Exception) { null }
                }
                if (list == null) js("nyxDnsLoadError(${JSONObject.quote(r.optString("error", "دریافت لیست ناموفق بود"))})")
                else { dnsItems = list; js("nyxDnsList(${JSONObject.quote(list.toString())})") }
            }.start()
        }

        @JavascriptInterface fun connectDns(index: Int) {
            runOnUiThread {
                val permission = VpnService.prepare(this@MainActivity)
                if (permission != null) { pendingDns = index; startActivityForResult(permission, REQ_VPN_DNS) }
                else startDns(index)
            }
        }

        @JavascriptInterface fun disconnectDns() {
            Thread { stopCod(false); js("nyxDnsReset()") }.start()
        }

        @JavascriptInterface fun dnsActive(): String {
            if (CodSession.index < 0 || CodSession.owner != "dns" || !CodDnsVpnService.running) return ""
            return JSONObject().put("index", CodSession.index).put("ping", CodSession.ping).toString()
        }

        @JavascriptInterface fun hasToken(): Boolean = Api.hasToken(this@MainActivity)

        @JavascriptInterface fun login(user: String, pass: String) {
            Thread {
                val r = Api.login(this@MainActivity, user.trim(), pass)
                js("nyxLogin(${JSONObject.quote(r.toString())})")
            }.start()
        }

        @JavascriptInterface fun logout() {
            Thread {
                job.incrementAndGet()
                stopWg()
                Api.logout(this@MainActivity)
                showWg("off")
                js("nyxLoggedOut()")
            }.start()
        }

        @JavascriptInterface fun account() {
            Thread {
                val r = if (Api.hasToken(this@MainActivity)) Api.post(this@MainActivity, "me")
                else JSONObject().put("ok", false).put("auth", false)
                js("nyxAccount(${JSONObject.quote(r.toString())})")
            }.start()
        }

        @JavascriptInterface fun codConfigs() {
            Thread {
                try {
                    val configs = CodDnsManager.load(this@MainActivity)
                    js("nyxCodConfigs(${JSONObject.quote(configs.toString())})")
                } catch (e: Exception) {
                    js("nyxCodLoadError(${JSONObject.quote(e.message ?: "دریافت کانفیگ ناموفق بود")})")
                }
            }.start()
        }

        @JavascriptInterface fun connectCod(index: Int) {
            runOnUiThread {
                val permission = VpnService.prepare(this@MainActivity)
                if (permission != null) {
                    pendingCod = index
                    startActivityForResult(permission, REQ_VPN_COD)
                } else startCod(index)
            }
        }

        @JavascriptInterface fun disconnectCod() {
            Thread {
                stopCod(false)
                js("nyxCodReset()")
            }.start()
        }

        /** Index/mode of the connected COD config, or "" — used to restore the cards after reopening the app. */
        @JavascriptInterface fun codActive(): String {
            val alive = when (CodSession.mode) {
                "dns" -> CodDnsVpnService.running
                "wireguard" -> WireGuardEngine.isUp()
                else -> false
            }
            if (CodSession.index < 0 || !alive || CodSession.owner != "cod") return ""
            return JSONObject().put("index", CodSession.index).put("mode", CodSession.mode).put("ping", CodSession.ping).toString()
        }
    }

    // ---------------------------------------------------------------- installed apps

    private fun launcherApps(): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return packageManager.queryIntentActivities(intent, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != packageName }
    }

    private fun isGame(app: ApplicationInfo, label: String): Boolean {
        val pkg = app.packageName
        val categoryGame = Build.VERSION.SDK_INT >= 26 && app.category == ApplicationInfo.CATEGORY_GAME
        @Suppress("DEPRECATION")
        val flagGame = (app.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        return categoryGame || flagGame || KNOWN_GAMES.any { pkg.startsWith(it) } ||
            GameCatalog.entries.any { GameCatalog.matches(it, pkg, label) } || GameCatalog.isSpeedtest(pkg)
    }

    /** Games for the tunnel; Speedtest is included so a speed test shows the speed through the VPN. */
    private fun games(): List<ApplicationInfo> =
        launcherApps().filter { isGame(it, it.loadLabel(packageManager).toString()) }

    private fun codPackages(): List<String> = launcherApps().map { it.packageName }.filter { GameCatalog.isCod(it) }

    private fun iconBase64(app: ApplicationInfo): String {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val icon = app.loadIcon(packageManager)
        icon.setBounds(0, 0, 96, 96)
        icon.draw(Canvas(bitmap))
        val png = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
        return Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
    }

    // ---------------------------------------------------------------- tunnel state

    @Suppress("DEPRECATION")
    private fun xrayServiceRunning(): Boolean = try {
        // From API 26 this only lists the app's own services, which is exactly what we need.
        getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == XrayVpnService::class.java.name }
    } catch (_: Exception) { false }

    /**
     * While connected: shows live ping and the exit IP (proof that traffic really leaves through the server),
     * and turns the button off if Android or another VPN app kills the tunnel.
     */
    private fun startWatchdog() {
        val id = job.get()
        Thread {
            val exit = GameServerProbe.exitInfo()
            if (exit != null && id == job.get() && state == "on") js("nyxExit(${JSONObject.quote(exit)})")
            while (id == job.get() && state == "on") {
                val ping = GameServerProbe.ping()
                if (id == job.get() && state == "on") js("nyxPing($ping)")
                try { Thread.sleep(4000) } catch (_: InterruptedException) { return@Thread }
                if (id != job.get() || state != "on") return@Thread
                if (!xrayServiceRunning()) { show("off"); return@Thread }
            }
        }.start()
    }

    // ---------------------------------------------------------------- gaming server

    private fun connect() {
        val id = job.incrementAndGet()
        show("busy")
        Thread {
            try {
                if (wgState != "off") { stopWg(); showWg("off") }
                stopCod(true)
                val apps = games()
                if (apps.none { !GameCatalog.isSpeedtest(it.packageName) }) { show("nogame"); return@Thread }
                val packages = ArrayList(apps.map { it.packageName })

                var cached = try { JSONArray(GameServerRepository.cachedJson(this)) } catch (_: Exception) { JSONArray() }
                if (cached.length() == 0) {
                    // First run: the list must be downloaded now (the three sources in parallel).
                    progress(id, "در حال دریافت لیست سرورها…")
                    try { GameServerRepository.sync(this) } catch (_: Exception) { }
                    cached = try { JSONArray(GameServerRepository.cachedJson(this)) } catch (_: Exception) { JSONArray() }
                } else if (!GameServerRepository.isFresh(this, 30 * 60 * 1000L)) {
                    // Use the saved list right away and refresh it in the background for next time.
                    Thread { try { GameServerRepository.sync(this) } catch (_: Exception) { } }.start()
                }
                if (cached.length() == 0) { if (id == job.get()) show("noservers"); return@Thread }

                // Servers are pinged 20 at a time; the fastest answering ones are tried right away,
                // and only if none of them works the next 20 are pinged.
                val ordered = ArrayList((0 until cached.length()).map { cached.getJSONObject(it) }.shuffled())
                GameServerRepository.lastOk(this)?.let { last ->
                    val position = ordered.indexOfFirst { it.optString("uri") == last }
                    if (position > 0) ordered.add(0, ordered.removeAt(position))
                }
                val deadline = System.currentTimeMillis() + 75_000
                var lastError = ""
                var offset = 0
                var answered = 0
                while (offset < ordered.size && System.currentTimeMillis() < deadline) {
                    if (id != job.get()) return@Thread
                    val batch = ordered.subList(offset, minOf(offset + BATCH, ordered.size)).toList()
                    offset += batch.size
                    progress(id, "تست سرورها… ($offset از ${ordered.size})")
                    val alive = pingBatch(batch)
                    answered += alive.size
                    for ((ping, server) in alive) {
                        if (id != job.get()) return@Thread
                        if (System.currentTimeMillis() > deadline) break
                        val uri = server.getString("uri")
                        progress(id, "اتصال به سرور (پینگ $ping ms)…")
                        try {
                            val config = V2RayUriParser.toXrayJson(uri)
                            XrayStatus.clear(this)
                            synchronized(job) {
                                if (id != job.get()) return@Thread
                                XrayVpnService.start(this, config, packages)
                            }
                            if (waitForTunnel(id)) {
                                GameServerRepository.saveLastOk(this, uri)
                                if (id == job.get()) { show("on"); startWatchdog() }
                                return@Thread
                            }
                            XrayStatus.read(this).takeIf { it.startsWith("error") }?.let { lastError = it.removePrefix("error:").trim() }
                        } catch (e: Exception) { lastError = e.message ?: "" }
                        // No stop here: the next start replaces the running Xray and tunnel by itself.
                    }
                }
                if (answered == 0 && lastError.isEmpty()) lastError = "هیچ سروری پاسخ نداد"
                if (id == job.get()) {
                    synchronized(job) { XrayVpnService.stop(this) }
                    show("fail", lastError.take(90))
                }
            } catch (e: Exception) {
                if (id == job.get()) show("fail", (e.message ?: "").take(90))
            }
        }.start()
    }

    /** True when the SOCKS probe works through the tunnel; false as soon as Xray reports an error or died. */
    private fun waitForTunnel(id: Int): Boolean {
        val start = System.currentTimeMillis()
        Thread.sleep(300)
        while (System.currentTimeMillis() - start < 6500) {
            if (id != job.get()) return false
            if (GameServerProbe.verifyOnce()) return true
            if (XrayStatus.read(this).startsWith("error")) return false
            if (System.currentTimeMillis() - start > 3000 && !xrayServiceRunning()) return false
            Thread.sleep(250)
        }
        return false
    }

    /** Pings one batch in parallel (TCP connect, max ~2.5 s); only the answering servers, fastest first. */
    private fun pingBatch(batch: List<JSONObject>): List<Pair<Long, JSONObject>> {
        val pool = Executors.newFixedThreadPool(maxOf(1, batch.size))
        try {
            val tasks = batch.map { server ->
                Callable {
                    val start = System.currentTimeMillis()
                    Socket().use { it.connect(InetSocketAddress(server.getString("host"), server.getInt("port")), 1500) }
                    Pair(System.currentTimeMillis() - start, server)
                }
            }
            return pool.invokeAll(tasks, 2500, TimeUnit.MILLISECONDS)
                .mapNotNull { future -> try { future.get() } catch (_: Exception) { null } }
                .sortedBy { it.first }
        } finally { pool.shutdownNow() }
    }

    /** Parallel TCP check so that dead servers are skipped before the slow tunnel test. */
    private fun fastest(all: JSONArray): List<JSONObject> {
        val candidates = (0 until all.length()).map { all.getJSONObject(it) }.shuffled().take(300)
        val pool = Executors.newFixedThreadPool(60)
        try {
            val tasks = candidates.map { server ->
                Callable {
                    val start = System.currentTimeMillis()
                    Socket().use { it.connect(InetSocketAddress(server.getString("host"), server.getInt("port")), 1200) }
                    Pair(System.currentTimeMillis() - start, server)
                }
            }
            return pool.invokeAll(tasks, 5, TimeUnit.SECONDS)
                .mapNotNull { future -> try { future.get() } catch (_: Exception) { null } }
                .sortedBy { it.first }.take(MAX_ATTEMPTS).map { it.second }
        } finally { pool.shutdownNow() }
    }

    private fun disconnect() {
        synchronized(job) {
            job.incrementAndGet()
            XrayVpnService.stop(this)
        }
        show("off")
    }

    // ---------------------------------------------------------------- subscription WireGuard (games only)

    /** Gets the WireGuard config from the host (only with an active subscription) and tunnels ONLY the installed games. */
    private fun connectWg(server: Int) {
        val id = job.incrementAndGet()
        show("off")
        wgState = "off"
        showWg("busy")
        Thread {
            try {
                if (!Api.hasToken(this)) { showWg("noauth"); js("nyxNeedLogin()"); return@Thread }
                stopCod(true)
                if (xrayServiceRunning()) XrayVpnService.stop(this)
                show("off")
                val apps = games()
                if (apps.none { !GameCatalog.isSpeedtest(it.packageName) }) { showWg("nogame"); return@Thread }
                wgProgress(id, "در حال بررسی اشتراک…")
                val r = Api.post(this, "config", JSONObject().put("server", server))
                if (id != job.get()) return@Thread
                if (!r.optBoolean("ok")) {
                    if (r.optBoolean("auth", true) == false) { showWg("noauth"); js("nyxNeedLogin()") }
                    else if (r.optString("code") == "expired") { showWg("expired"); js("nyxAccountRefresh()") }
                    else showWg("fail", r.optString("error").take(90))
                    return@Thread
                }
                wgProgress(id, "در حال برقراری تونل بازی…")
                WireGuardEngine.connect(applicationContext, r.getString("config"), apps.map { it.packageName })
                if (id != job.get()) { stopWg(); return@Thread }
                gamingWg = true
                wgExpiryAt = SystemClock.elapsedRealtime() + r.optLong("remaining") * 1000
                showWg("on")
                js("nyxExpiry(${r.optLong("remaining")})")
                startWgWatchdog()
            } catch (e: Exception) {
                if (id == job.get()) showWg("fail", (e.message ?: "").take(90))
            }
        }.start()
    }

    private fun wgProgress(id: Int, text: String) {
        if (id == job.get()) js("nyxWgProgress(${JSONObject.quote(text)})")
    }

    private fun showWg(value: String, detail: String = "") {
        wgState = value
        js("nyxWgState('$value',${JSONObject.quote(detail)})")
    }

    private fun stopWg() {
        gamingWg = false
        try { if (WireGuardEngine.isUp()) WireGuardEngine.disconnect(applicationContext) } catch (_: Exception) { }
    }

    /** Turns the button off when the tunnel dies or the subscription time runs out. */
    private fun startWgWatchdog() {
        val id = job.get()
        Thread {
            while (id == job.get() && wgState == "on") {
                try { Thread.sleep(3000) } catch (_: InterruptedException) { return@Thread }
                if (id != job.get() || wgState != "on") return@Thread
                if (!WireGuardEngine.isUp()) { showWg("off"); return@Thread }
                if (SystemClock.elapsedRealtime() >= wgExpiryAt) {
                    job.incrementAndGet(); stopWg(); showWg("expired"); js("nyxAccountRefresh()"); return@Thread
                }
            }
        }.start()
    }

    // ---------------------------------------------------------------- Call of Duty config

    /** Android allows one VPN at a time, so starting COD first stops the gaming-server tunnel. */
    private fun startCod(index: Int) {
        Thread {
            try {
                val configs = CodDnsManager.load(this)
                if (index < 0 || index >= configs.length()) throw IllegalArgumentException("کانفیگ پیدا نشد")
                val item = configs.getJSONObject(index)
                val packages = codPackages()
                if (packages.isEmpty()) throw IllegalStateException("کالاف دیوتی روی این گوشی نصب نیست")

                val wireGuard = CodDnsManager.wireGuardConfig(item)
                var ping = 0L
                val working = ArrayList<String>()
                if (wireGuard == null) {
                    val servers = CodDnsManager.dnsServers(item).filter { IPV4.matches(it) }
                    if (servers.isEmpty()) throw IllegalArgumentException("در کانفیگ، DNS از نوع IPv4 وجود ندارد")
                    var lastError: Exception? = null
                    var best = Long.MAX_VALUE
                    for (server in servers) {
                        try {
                            val time = CodDnsManager.testDns(server)
                            working.add(server)
                            if (time < best) best = time
                        } catch (e: Exception) { lastError = e }
                    }
                    if (working.isEmpty()) throw lastError ?: IllegalStateException("DNS پاسخگو نیست")
                    ping = best
                }

                job.incrementAndGet()
                if (xrayServiceRunning()) XrayVpnService.stop(this)
                show("off")
                showWg("off")
                stopCod(false)
                Thread.sleep(300)

                if (wireGuard != null) {
                    WireGuardEngine.connect(applicationContext, wireGuard, packages)
                    CodSession.set(index, "wireguard", 0)
                } else {
                    CodDnsVpnService.start(this, working, packages)
                    if (!CodDnsVpnService.awaitRunning(5000)) throw IllegalStateException("ساخت VPN ناموفق بود")
                    CodSession.set(index, "dns", ping)
                }
                val result = JSONObject().put("ok", true).put("mode", CodSession.mode).put("ping", CodSession.ping)
                js("nyxCodResult($index,$result)")
            } catch (e: Exception) {
                val result = JSONObject().put("ok", false).put("error", e.message ?: "اتصال ناموفق بود")
                js("nyxCodResult($index,$result)")
            }
        }.start()
    }

    // ---------------------------------------------------------------- gaming DNS tab

    private fun packagesForGame(game: String): List<String> {
        if (game.isBlank()) return games().map { it.packageName }
        if (game == "cod") return codPackages()
        val entry = GameCatalog.entries.firstOrNull { it.id == game } ?: return emptyList()
        return launcherApps()
            .filter { GameCatalog.matches(entry, it.packageName, it.loadLabel(packageManager).toString()) }
            .map { it.packageName }
    }

    /** DNS-only tunnel for the games (or the one game named in the host entry). Other traffic is untouched. */
    private fun startDns(index: Int) {
        Thread {
            try {
                if (index < 0 || index >= dnsItems.length()) throw IllegalArgumentException("DNS پیدا نشد")
                val item = dnsItems.getJSONObject(index)
                val servers = item.optString("dns").split(',', ' ', '\n', '\r', ';').map { it.trim() }.filter { IPV4.matches(it) }
                if (servers.isEmpty()) throw IllegalArgumentException("آدرس DNS معتبر نیست")
                val packages = packagesForGame(item.optString("game"))
                if (packages.isEmpty()) throw IllegalStateException("بازی مربوط به این DNS روی گوشی نصب نیست")

                val working = ArrayList<String>()
                var best = Long.MAX_VALUE
                var lastError: Exception? = null
                for (server in servers) {
                    try {
                        val time = CodDnsManager.testDns(server)
                        working.add(server)
                        if (time < best) best = time
                    } catch (e: Exception) { lastError = e }
                }
                if (working.isEmpty()) throw lastError ?: IllegalStateException("DNS پاسخگو نیست")

                job.incrementAndGet()
                if (xrayServiceRunning()) XrayVpnService.stop(this)
                show("off")
                showWg("off")
                stopCod(false)
                js("nyxCodReset()")
                Thread.sleep(300)

                CodDnsVpnService.start(this, working, packages)
                if (!CodDnsVpnService.awaitRunning(5000)) throw IllegalStateException("ساخت اتصال ناموفق بود")
                CodSession.set(index, "dns", best, "dns")
                js("nyxDnsResult($index,${JSONObject().put("ok", true).put("ping", best)})")
            } catch (e: Exception) {
                js("nyxDnsResult($index,${JSONObject().put("ok", false).put("error", e.message ?: "اتصال ناموفق بود")})")
            }
        }.start()
    }

    /** Background thread only (WireGuard's setState blocks). */
    private fun stopCod(notifyUi: Boolean) {
        gamingWg = false
        try { CodDnsVpnService.stop(this) } catch (_: Exception) { }
        try { if (WireGuardEngine.isUp()) WireGuardEngine.disconnect(applicationContext) } catch (_: Exception) { }
        CodSession.clear()
        js("nyxDnsReset()")
        if (notifyUi) js("nyxCodReset()")
    }

    // ---------------------------------------------------------------- UI plumbing

    private fun progress(id: Int, text: String) {
        if (id == job.get()) js("nyxProgress(${JSONObject.quote(text)})")
    }

    private fun show(value: String, detail: String = "") {
        state = value
        js("nyxState('$value',${JSONObject.quote(detail)})")
    }

    private fun js(code: String) {
        if (::webView.isInitialized) webView.post { webView.evaluateJavascript(code, null) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_VPN -> if (resultCode == RESULT_OK) connect() else show("denied")
            REQ_VPN_DNS -> {
                val index = pendingDns
                pendingDns = -1
                if (index < 0) return
                if (resultCode == RESULT_OK) startDns(index)
                else js("nyxDnsResult($index,${JSONObject().put("ok", false).put("error", "مجوز VPN تأیید نشد")})")
            }
            REQ_VPN_WG -> if (resultCode == RESULT_OK) connectWg(pendingWgServer) else showWg("denied")
            REQ_VPN_COD -> {
                val index = pendingCod
                pendingCod = -1
                if (index < 0) return
                if (resultCode == RESULT_OK) startCod(index)
                else js("nyxCodResult($index,${JSONObject().put("ok", false).put("error", "مجوز VPN تأیید نشد")})")
            }
        }
    }

    companion object {
        @Volatile private var gamingWg = false
        @Volatile private var wgExpiryAt = 0L
        private const val REQ_VPN = 701
        private const val REQ_VPN_COD = 702
        private const val REQ_VPN_WG = 703
        private const val REQ_VPN_DNS = 704
        private const val MAX_ATTEMPTS = 12
        private const val BATCH = 20
        private val IPV4 = Regex("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$")
        private val KNOWN_GAMES = listOf(
            "com.tencent.ig", "com.pubg.", "com.activision.callofduty", "com.dts.freefire",
            "com.mobile.legends", "com.epicgames.fortnite", "jp.konami.pesam", "com.supercell.",
            "com.garena.game", "com.proxima.dfm", "com.roblox.client", "com.miHoYo."
        )
    }
}
