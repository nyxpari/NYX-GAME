package com.nyxgame.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Executors

/** The :xray process cannot share memory with the UI, so start-up results travel through a small file. */
object XrayStatus {
    private fun file(context: Context) = File(context.cacheDir, "xray_status.txt")
    fun write(context: Context, text: String) { try { file(context).writeText(text) } catch (_: Exception) { } }
    fun clear(context: Context) { try { file(context).delete() } catch (_: Exception) { } }
    fun read(context: Context): String = try { file(context).readText() } catch (_: Exception) { "" }
}

/**
 * Runs in the dedicated :xray process so libXray's Go runtime is never loaded
 * in the same process as WireGuard's independently built wireguard-go runtime.
 */
class XrayVpnService : VpnService() {
    private val executor = Executors.newSingleThreadExecutor()
    private var tun: ParcelFileDescriptor? = null
    private var xrayClass: Class<*>? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startAsForeground()
                val config = intent.getStringExtra(EXTRA_CONFIG)
                val packages = intent.getStringArrayListExtra(EXTRA_PACKAGES) ?: arrayListOf()
                if (config.isNullOrBlank()) {
                    stopWithError("کانفیگ Xray خالی است")
                    return START_NOT_STICKY
                }
                executor.execute { startXray(config, packages) }
            }
            ACTION_STOP -> executor.execute {
                stopXray()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        // Not sticky: a restarted, empty service would look "running" without any tunnel behind it.
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val channelId = "nyx_vpn"
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "NYX VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        @Suppress("DEPRECATION")
        val base = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId) else Notification.Builder(this)
        val notification = base
            .setContentTitle("NYX-GAME")
            .setContentText("موتور Xray در حال اجراست")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(41, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(41, notification)
        }
    }

    private fun startXray(rawConfig: String, selectedPackages: List<String>) {
        try {
            stopXray()
            val builder = Builder()
                .setSession("NYX-GAME Xray")
                .setMtu(1500)
                .addAddress("10.88.0.1", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
            if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
            if (selectedPackages.isEmpty()) {
                throw IllegalArgumentException("ابتدا حداقل یک بازی را انتخاب کن")
            }
            var allowed = 0
            selectedPackages.distinct().forEach { pkg ->
                try { builder.addAllowedApplication(pkg); allowed++ }
                catch (e: Exception) { Log.w(TAG, "Skipping unavailable package: $pkg", e) }
            }
            // With no allowed app Android would route EVERY app through the tunnel.
            if (allowed == 0) throw IllegalStateException("هیچ‌کدام از بازی‌ها برای VPN قابل استفاده نبود")
            tun = builder.establish() ?: throw IllegalStateException("ساخت رابط VPN ناموفق بود")
            val fd = tun!!.fd

            val config = JSONObject(rawConfig)
            val env = config.optJSONObject("env") ?: JSONObject().also { config.put("env", it) }
            env.put("xray.tun.fd", fd.toString())
            // Without a TUN inbound the games' packets never reach Xray.
            config.getJSONArray("inbounds").put(
                JSONObject().put("tag", "tun").put("protocol", "tun").put("port", 0)
                    .put("settings", JSONObject().put("name", "xray0").put("mtu", 1500))
            )

            val clazz = Class.forName("libXray.LibXray")
            xrayClass = clazz
            // Our own process is not in the allowed-app list, so Xray's sockets never enter the tunnel.
            // Protecting them is only a safety net and must never block the start.
            try { registerProtectController(clazz) } catch (e: Throwable) { Log.w(TAG, "Socket protect unavailable", e) }
            val request = JSONObject()
                .put("apiVersion", 3)
                .put("method", "runXray")
                .put("payload", JSONObject().put("xrayJson", config.toString()))
            val response = invokeLibXray(clazz, request.toString())
            val result = JSONObject(response)
            if (!result.optBoolean("success", false)) {
                throw IllegalStateException(result.optString("error", "Xray failed to start"))
            }
            XrayStatus.write(this, "running")
        } catch (e: Throwable) {
            Log.e(TAG, "Xray startup failed", e)
            XrayStatus.write(this, "error: " + (e.message ?: e.javaClass.simpleName).take(160))
            stopXray()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun registerProtectController(clazz: Class<*>) {
        val iface = Class.forName("libXray.DialerController")
        val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            if (method.name.equals("protectFd", true)) protect((args?.get(0) as Number).toInt()) else false
        }
        clazz.methods.firstOrNull { it.name.equals("registerDialerController", true) && it.parameterTypes.size == 1 }
            ?.invoke(null, proxy)
        clazz.methods.firstOrNull { it.name.equals("setDNS", true) && it.parameterTypes.size == 2 }
            ?.invoke(null, proxy, "1.1.1.1:53")
    }

    private fun invokeLibXray(clazz: Class<*>, request: String): String {
        val method = clazz.methods.firstOrNull {
            it.name.equals("invoke", true) && it.parameterTypes.contentEquals(arrayOf(String::class.java))
        } ?: throw NoSuchMethodException("LibXray.invoke(String) not found")
        return method.invoke(null, request) as? String
            ?: throw IllegalStateException("Empty response from libXray")
    }

    private fun stopXray() {
        try {
            val clazz = xrayClass ?: Class.forName("libXray.LibXray")
            val request = JSONObject().put("apiVersion", 3).put("method", "stopXray").put("payload", JSONObject())
            invokeLibXray(clazz, request.toString())
            clazz.methods.firstOrNull { it.name.equals("resetDNS", true) && it.parameterTypes.isEmpty() }?.invoke(null)
        } catch (e: Throwable) {
            Log.w(TAG, "Xray stop requested", e)
        } finally {
            try { tun?.close() } catch (_: Exception) {}
            tun = null
        }
    }

    private fun stopWithError(message: String) {
        Log.e(TAG, message)
        XrayStatus.write(this, "error: $message")
        stopSelf()
    }

    /** Another VPN app took over (or the user removed the permission). */
    override fun onRevoke() {
        executor.execute {
            stopXray()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        executor.execute { stopXray() }
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = super.onBind(intent)

    companion object {
        const val ACTION_START = "com.nyxgame.app.XRAY_START"
        const val ACTION_STOP = "com.nyxgame.app.XRAY_STOP"
        const val EXTRA_CONFIG = "xray_config"
        const val EXTRA_PACKAGES = "selected_packages"
        private const val TAG = "NYX-XRAY"

        fun start(context: Context, config: String, selectedPackages: ArrayList<String>) {
            val intent = Intent(context, XrayVpnService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CONFIG, config)
                .putStringArrayListExtra(EXTRA_PACKAGES, selectedPackages)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, XrayVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}
