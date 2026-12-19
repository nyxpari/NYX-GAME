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
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

/** Which Call of Duty config is connected right now (for restoring the UI when the app is reopened). */
object CodSession {
    @Volatile var index = -1
    @Volatile var mode = ""
    @Volatile var ping = 0L
    /** "cod" = Call of Duty tab, "dns" = gaming DNS tab (both use the same DNS tunnel service). */
    @Volatile var owner = "cod"
    fun set(index: Int, mode: String, ping: Long, owner: String = "cod") {
        this.index = index; this.mode = mode; this.ping = ping; this.owner = owner
    }
    fun clear() { index = -1; mode = ""; ping = 0; owner = "cod" }
}
}

/**
 * DNS-only tunnel for the Call of Duty apps. Only the DNS server addresses are routed into the TUN,
 * so the game's normal traffic is untouched; each UDP/53 query is forwarded (through a protected
 * socket) to the DNS server chosen in the config and the answer is written back.
 */
class CodDnsVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var reader: Thread? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val writeLock = Any()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startAsForeground()
                begin(
                    intent.getStringArrayListExtra(EXTRA_DNS) ?: arrayListOf(),
                    intent.getStringArrayListExtra(EXTRA_PACKAGES) ?: arrayListOf()
                )
            }
            ACTION_STOP -> {
                end()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val channelId = "nyx_vpn"
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(channelId, "NYX VPN", NotificationManager.IMPORTANCE_LOW))
        }
        @Suppress("DEPRECATION")
        val base = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId) else Notification.Builder(this)
        val notification = base
            .setContentTitle("NYX-GAME")
            .setContentText("DNS گیمینگ فعال است")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(42, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(42, notification)
        }
    }

    private fun begin(dns: List<String>, packages: List<String>) {
        end()
        try {
            if (dns.isEmpty()) throw IllegalArgumentException("DNS خالی است")
            val builder = Builder()
                .setSession("NYX COD DNS")
                .setMtu(1500)
                .setBlocking(false)
                .addAddress("10.99.0.1", 32)
            dns.forEach { builder.addDnsServer(it); builder.addRoute(it, 32) }
            if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
            var allowed = 0
            packages.distinct().forEach { pkg ->
                try { builder.addAllowedApplication(pkg); allowed++ }
                catch (e: Exception) { Log.w(TAG, "Skipping unavailable package: $pkg", e) }
            }
            // With no allowed app Android would send every app's DNS through this service.
            if (allowed == 0) throw IllegalStateException("کالاف دیوتی پیدا نشد")
            val pfd = builder.establish() ?: throw IllegalStateException("ساخت رابط VPN ناموفق بود")
            tun = pfd
            running = true
            reader = Thread { loop(pfd) }.also { it.start() }
        } catch (e: Exception) {
            Log.e(TAG, "DNS tunnel failed", e)
            end()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun loop(pfd: ParcelFileDescriptor) {
        val fd = pfd.fileDescriptor
        val output = FileOutputStream(fd)
        val buffer = ByteArray(32767)
        val poll = StructPollfd()
        poll.fd = fd
        poll.events = OsConstants.POLLIN.toShort()
        try {
            while (running) {
                poll.revents = 0
                val ready = try { Os.poll(arrayOf(poll), 500) } catch (_: ErrnoException) { 0 }
                if (!running) break
                if (ready <= 0) continue
                val n = try { Os.read(fd, buffer, 0, buffer.size) } catch (_: ErrnoException) { 0 }
                if (n <= 0) continue
                val packet = buffer.copyOf(n)
                pool.execute { answer(packet, output) }
            }
        } catch (_: Exception) { }
    }

    private fun answer(p: ByteArray, output: FileOutputStream) {
        try {
            if (p.size < 28 || (p[0].toInt() shr 4) != 4) return
            val ihl = (p[0].toInt() and 0x0f) * 4
            if (ihl < 20 || p.size < ihl + 8) return
            if ((p[9].toInt() and 0xff) != 17) return          // UDP only
            if (u16(p, ihl + 2) != 53) return                    // DNS only
            val total = minOf(u16(p, 2), p.size)
            val length = total - ihl - 8
            if (length <= 0) return
            val srcIp = p.copyOfRange(12, 16)
            val dstIp = p.copyOfRange(16, 20)
            val srcPort = u16(p, ihl)
            val query = p.copyOfRange(ihl + 8, ihl + 8 + length)

            val reply = DatagramSocket().use { socket ->
                protect(socket)
                socket.soTimeout = 3000
                socket.connect(InetAddress.getByAddress(dstIp), 53)
                socket.send(DatagramPacket(query, query.size))
                val buf = ByteArray(4096)
                val response = DatagramPacket(buf, buf.size)
                socket.receive(response)
                buf.copyOf(response.length)
            }

            val out = ByteArray(28 + reply.size)
            out[0] = 0x45
            put16(out, 2, out.size)
            put16(out, 6, 0x4000)
            out[8] = 64
            out[9] = 17
            System.arraycopy(dstIp, 0, out, 12, 4)   // the DNS server is now the sender
            System.arraycopy(srcIp, 0, out, 16, 4)
            put16(out, 10, checksum(out, 20))
            put16(out, 20, 53)
            put16(out, 22, srcPort)
            put16(out, 24, 8 + reply.size)
            System.arraycopy(reply, 0, out, 28, reply.size)
            synchronized(writeLock) { output.write(out) }
        } catch (_: Exception) { }
    }

    private fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

    private fun put16(b: ByteArray, off: Int, value: Int) {
        b[off] = (value shr 8).toByte()
        b[off + 1] = value.toByte()
    }

    private fun checksum(b: ByteArray, length: Int): Int {
        var sum = 0
        var i = 0
        while (i < length) { sum += u16(b, i); i += 2 }
        while (sum shr 16 != 0) sum = (sum and 0xffff) + (sum shr 16)
        return sum.inv() and 0xffff
    }

    private fun end() {
        running = false
        try { tun?.close() } catch (_: Exception) { }
        tun = null
        reader = null
        CodSession.clear()
    }

    /** Another VPN took over, or the permission was removed. */
    override fun onRevoke() {
        end()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        pool.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.nyxgame.app.COD_DNS_START"
        const val ACTION_STOP = "com.nyxgame.app.COD_DNS_STOP"
        const val EXTRA_DNS = "dns_servers"
        const val EXTRA_PACKAGES = "packages"
        private const val TAG = "NYX-COD-DNS"

        @Volatile var running = false

        fun start(context: Context, dns: List<String>, packages: List<String>) {
            val intent = Intent(context, CodDnsVpnService::class.java)
                .setAction(ACTION_START)
                .putStringArrayListExtra(EXTRA_DNS, ArrayList(dns))
                .putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(packages))
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        fun stop(context: Context) {
            if (!running) return
            context.startService(Intent(context, CodDnsVpnService::class.java).setAction(ACTION_STOP))
        }

        fun awaitRunning(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (running) return true
                try { Thread.sleep(100) } catch (_: InterruptedException) { return false }
            }
            return running
        }
    }
}
