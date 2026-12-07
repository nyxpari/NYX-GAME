package com.nyxgame.app

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream

/**
 * Official WireGuard Android tunnel library (wireguard-go userspace backend).
 * The tunnel is limited to the given apps through the wg-quick key IncludedApplications.
 */
object WireGuardEngine {
    private var backend: GoBackend? = null

    @Volatile
    var lastState: Tunnel.State = Tunnel.State.DOWN
        private set

    private val tunnel = object : Tunnel {
        override fun getName(): String = "NYX-GAME"
        override fun onStateChange(newState: Tunnel.State) { lastState = newState }
    }

    fun isUp(): Boolean = lastState == Tunnel.State.UP

    /** Blocking: call from a background thread, after VpnService.prepare() was approved. */
    @Synchronized
    fun connect(context: Context, configText: String, packages: List<String>) {
        require(configText.contains("[Interface]", true) && configText.contains("[Peer]", true)) {
            "کانفیگ WireGuard معتبر نیست"
        }
        require(packages.isNotEmpty()) { "بازی‌ای برای اتصال پیدا نشد" }
        val goBackend = backend ?: GoBackend(context.applicationContext).also { backend = it }
        val config = Config.parse(ByteArrayInputStream(withIncludedApps(configText, packages).toByteArray(Charsets.UTF_8)))
        goBackend.setState(tunnel, Tunnel.State.UP, config)
    }

    @Synchronized
    fun disconnect(context: Context) {
        val goBackend = backend ?: return
        goBackend.setState(tunnel, Tunnel.State.DOWN, null)
    }

    private fun withIncludedApps(text: String, packages: List<String>): String {
        val out = ArrayList<String>()
        var inserted = false
        text.lineSequence().forEach { line ->
            val key = line.trim().substringBefore('=').trim().lowercase()
            if (key == "includedapplications" || key == "excludedapplications") return@forEach
            out.add(line)
            if (!inserted && line.trim().equals("[Interface]", true)) {
                out.add("IncludedApplications = " + packages.joinToString(", "))
                inserted = true
            }
        }
        require(inserted) { "بخش [Interface] در کانفیگ پیدا نشد" }
        return out.joinToString("\n")
    }
}
