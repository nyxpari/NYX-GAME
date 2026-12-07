package com.nyxgame.app

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream

/**
 * Uses the official WireGuard Android tunnel library and its wireguard-go userspace backend.
 * A real, valid wg-quick configuration is required.
 */
class WireGuardEngine(context: Context) {
    private val backend = GoBackend(context.applicationContext)
    private val tunnel = object : Tunnel {
        override fun getName(): String = "NYX-GAME"
        override fun onStateChange(newState: Tunnel.State) {
            lastState = newState
        }
    }

    @Volatile
    var lastState: Tunnel.State = Tunnel.State.DOWN
        private set

    fun connect(configText: String) {
        require(configText.contains("[Interface]") && configText.contains("[Peer]")) {
            "کانفیگ WireGuard معتبر نیست"
        }
        val config = Config.parse(ByteArrayInputStream(configText.toByteArray(Charsets.UTF_8)))
        backend.setState(tunnel, Tunnel.State.UP, config)
    }

    fun disconnect() {
        backend.setState(tunnel, Tunnel.State.DOWN, null)
    }
}
