package com.androwall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import com.androwall.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VpnTrackerService : VpnService() {

    private var vpnThread: Thread? = null
    private var vpnInterface: ParcelFileDescriptor? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val writeMutex = Mutex()
    private var initialized = false

    /** True when establish() failed because the user never granted VPN consent. */
    @Volatile
    private var needsConsent = false

    /** True when per-app mode has no enabled app and system-wide mode is off. */
    @Volatile
    private var noTargets = false

    @Volatile
    private var vpnGeneration = 0L

    // Pre-filtered to isEnabled — updated reactively from DB
    @Volatile
    private var cachedRules: List<FilterRule> = emptyList()

    companion object {
        private const val TAG = "Androwall"
        private const val CHANNEL_ID = "vpn_channel"
        private const val NOTIF_ID = 1
        private const val DNS_SERVER = "8.8.8.8"
        private const val DNS_PORT = 53
        private const val PREFS_NAME = "androwall_prefs"
        private const val KEY_MODE = "filter_mode"
        private const val KEY_SYSTEM_WIDE = "system_wide"

        const val ACTION_START_VPN = "com.androwall.ACTION_START_VPN"
        const val ACTION_STOP_VPN = "com.androwall.ACTION_STOP_VPN"
        const val ACTION_RESTART_VPN = "com.androwall.ACTION_RESTART_VPN"
        const val ACTION_CLOSE = "com.androwall.ACTION_CLOSE"

        // Fired by deleteIntent when OS removes the notification (API 34+ clear-all).
        // Re-posts immediately so the persistent notification is never truly gone.
        // The ONLY valid removal path is the CLOSE button.
        const val ACTION_REPOST_NOTIF = "com.androwall.ACTION_REPOST_NOTIF"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        private val _filterMode = MutableStateFlow(FilterMode.BLACKLIST)
        val filterMode: StateFlow<FilterMode> = _filterMode

        private val _systemWide = MutableStateFlow(false)

        /** When true, VPN tunnels ALL apps for DNS — no per-app selection needed. */
        val systemWide: StateFlow<Boolean> = _systemWide

        fun loadPersistedMode(context: Context) {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, FilterMode.BLACKLIST.name) ?: FilterMode.BLACKLIST.name
            _filterMode.value = runCatching { FilterMode.valueOf(raw) }
                .getOrDefault(FilterMode.BLACKLIST)
        }

        fun setFilterMode(context: Context, mode: FilterMode) {
            _filterMode.value = mode
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_MODE, mode.name).apply()
        }

        fun loadPersistedSystemWide(context: Context) {
            _systemWide.value = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_SYSTEM_WIDE, false)
        }

        fun setSystemWide(context: Context, enabled: Boolean) {
            _systemWide.value = enabled
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SYSTEM_WIDE, enabled).apply()
        }

        /**
         * Wakes a visible Quick Settings tile so it re-reads [isRunning] the
         * instant a state change lands from the app, a notification action or
         * the service itself. No-op when the tile isn't on screen.
         */
        fun requestTileRefresh(context: Context) {
            runCatching {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, VpnTileService::class.java)
                )
            }
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every entry point (app UI, notification action, QS tile, OS restart)
        // must bring up prefs + rule cache + the foreground notification.
        // ACTION_START_VPN used to skip this and start with empty rules.
        ensureInitialized()

        when (intent?.action) {

            ACTION_STOP_VPN -> {
                stopVpn()
                return START_STICKY
            }

            ACTION_START_VPN -> {
                startVpn()
                return START_STICKY
            }

            ACTION_RESTART_VPN -> {
                stopVpn()
                startVpn()
                return START_STICKY
            }

            ACTION_CLOSE -> {
                // 1. Tear down VPN tunnel
                stopVpn()
                // 2. Remove persistent notification
                stopForeground(STOP_FOREGROUND_REMOVE)
                // 3. Kill service entirely — nothing runs in background after this
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_REPOST_NOTIF -> {
                // OS dismissed the notification — re-post before the user notices
                startForeground(NOTIF_ID, buildNotification(_isRunning.value))
                requestTileRefresh(this)
                return START_STICKY
            }
        }

        // ── Normal start (app UI or system restart) ───────────────────────────
        startVpn()
        return START_STICKY
    }

    private fun ensureInitialized() {
        if (initialized) return
        initialized = true
        loadPersistedMode(this)
        loadPersistedSystemWide(this)
        startForeground(NOTIF_ID, buildNotification(running = false))

        // Initialize EasyList filter engine (auto-updates if stale)
        FilterListRepo.init(this)

        // Keep rule cache in sync reactively
        serviceScope.launch {
            AppDatabase.getDatabase(this@VpnTrackerService)
                .appDao().getAllRules().collect { rules ->
                    cachedRules = rules.filter { it.isEnabled }
                    Log.d(TAG, "Rule cache updated — ${cachedRules.size} active entries")
                }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        vpnThread?.interrupt()
        _isRunning.value = false
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        initialized = false
        super.onDestroy()
    }

    // ── VPN start / stop ──────────────────────────────────────────────────────

    private fun startVpn() {
        if (vpnThread?.isAlive == true) return

        val myGen = ++vpnGeneration

        Thread({
            try {
                if (setupVpn()) {
                    if (myGen != vpnGeneration) return@Thread
                    needsConsent = false
                    _isRunning.value = true
                    publishState(running = true)
                    processPackets()          // blocks until interrupted
                } else {
                    if (myGen != vpnGeneration) return@Thread
                    // Distinguish "nothing to filter" from "consent never granted"
                    needsConsent = !noTargets && vpnInterface == null &&
                            VpnService.prepare(this) != null
                    Log.w(TAG, "startVpn: no enabled apps or establish() returned null")
                    publishState(running = false)
                }
            } catch (e: Exception) {
                Log.e(TAG, "VPN thread error", e)
            } finally {
                if (myGen == vpnGeneration) {
                    _isRunning.value = false
                    vpnThread = null
                    runCatching { vpnInterface?.close() }
                    vpnInterface = null
                    publishState(running = false)
                }
            }
        }, "VpnTrackerThread").also { vpnThread = it }.start()
    }

    /**
     * Closes the TUN interface and stops the packet loop.
     * Service stays alive in standby — notification switches to STANDBY state
     * so the user can re-enable without opening the app.
     */
    private fun stopVpn() {
        vpnThread?.interrupt()
        vpnThread = null
        vpnGeneration++   // invalidate any stale thread's finally block
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        _isRunning.value = false
        needsConsent = false
        publishState(running = false)
        Log.d(TAG, "VPN tunnel closed — service now in standby")
    }

    // ── VPN setup ─────────────────────────────────────────────────────────────

    private fun setupVpn(): Boolean {
        val db = AppDatabase.getDatabase(this)
        val configs = runBlocking { db.appDao().getAllAppConfigs().first() }
        val enabled = configs.filter { it.isFilteringEnabled }

        // System-wide mode: tunnel all apps. Per-app mode: require at least one enabled.
        if (!_systemWide.value && enabled.isEmpty()) {
            noTargets = true
            return false
        }
        noTargets = false

        val builder = Builder()
            .setSession("Androwall")
            .addAddress("10.0.0.2", 32)
            .addDnsServer(DNS_SERVER)
            .addRoute(DNS_SERVER, 32)   // only tunnel DNS-server traffic
            .setBlocking(true)           // blocking read avoids busy-loop

        if (_systemWide.value) {
            // No addAllowedApplication → VPN tunnels ALL apps' DNS
            Log.d(TAG, "VPN setup: system-wide mode (all apps)")
        } else {
            enabled.forEach { cfg ->
                try {
                    builder.addAllowedApplication(cfg.packageName)
                } catch (e: Exception) {
                    Log.w(TAG, "Skipped unknown package: ${cfg.packageName}")
                }
            }
            Log.d(TAG, "VPN setup: per-app mode, apps=${enabled.size}")
        }

        vpnInterface = builder.establish()
        Log.d(TAG, "VPN established=${vpnInterface != null}")
        return vpnInterface != null
    }

    // ── Packet loop ───────────────────────────────────────────────────────────

    /**
     * Blocking read on dedicated VPN thread.
     * Each packet is snapshot-copied and dispatched to Dispatchers.IO so
     * a slow upstream DNS response never stalls subsequent packets.
     */
    private fun processPackets() {
        val fis = FileInputStream(vpnInterface!!.fileDescriptor)
        val fos = FileOutputStream(vpnInterface!!.fileDescriptor)
        val buf = ByteArray(32768)
        val db = AppDatabase.getDatabase(this)
        Log.d(TAG, "Packet loop started")

        while (!Thread.currentThread().isInterrupted) {
            try {
                val len = fis.read(buf)
                if (len <= 0) continue
                val pkt = buf.copyOf(len)           // snapshot before next read
                serviceScope.launch { handlePacket(pkt, fos, db) }
            } catch (e: Exception) {
                if (Thread.currentThread().isInterrupted) break
                Log.e(TAG, "Read error", e)
            }
        }
        Log.d(TAG, "Packet loop ended")
    }

    private suspend fun handlePacket(raw: ByteArray, fos: FileOutputStream, db: AppDatabase) {
        val info = parseDns(raw) ?: return
        val blocked = isDomainBlocked(info.domain)
        Log.d(TAG, "DNS ${info.domain} → ${if (blocked) "BLOCKED" else "allow"}")
        logConnection(db, info.domain, blocked)

        val resp = if (blocked) buildNxdomain(info.dnsPayload)
        else forwardDns(info.dnsPayload) ?: return

        val reply = buildIpUdpPacket(
            srcIp = info.dstIp, srcPort = DNS_PORT,
            dstIp = info.srcIp, dstPort = info.srcPort,
            payload = resp
        )
        writeMutex.withLock { fos.write(reply) }
    }

    // ── DNS parsing ───────────────────────────────────────────────────────────

    private data class DnsInfo(
        val domain: String, val dnsPayload: ByteArray,
        val srcIp: ByteArray, val srcPort: Int, val dstIp: ByteArray
    )

    private fun parseDns(raw: ByteArray): DnsInfo? {
        val len = raw.size
        if (len < 28) return null
        val pkt = ByteBuffer.wrap(raw, 0, len).order(ByteOrder.BIG_ENDIAN)
        val vIhl = pkt.get(0).toInt() and 0xFF
        if (vIhl ushr 4 != 4) return null
        val ihl = (vIhl and 0x0F) * 4
        if (len < ihl + 8 || pkt.get(9).toInt() and 0xFF != 17) return null

        val srcIp = ByteArray(4).also { pkt.position(12); pkt.get(it) }
        val dstIp = ByteArray(4).also { pkt.get(it) }

        pkt.position(ihl)
        val srcPort = pkt.short.toInt() and 0xFFFF
        val dstPort = pkt.short.toInt() and 0xFFFF
        if (dstPort != DNS_PORT) return null
        val udpDataLen = (pkt.short.toInt() and 0xFFFF) - 8
        pkt.short                                           // skip UDP checksum
        if (udpDataLen < 12) return null

        val dns = ByteArray(udpDataLen).also { pkt.get(it) }
        val domain = parseDnsName(dns, 12)
        if (domain.isEmpty()) return null
        return DnsInfo(domain, dns, srcIp, srcPort, dstIp)
    }

    private fun parseDnsName(dns: ByteArray, start: Int): String {
        val sb = StringBuilder();
        var pos = start
        return runCatching {
            while (pos < dns.size) {
                val l = dns[pos].toInt() and 0xFF
                if (l == 0 || l and 0xC0 == 0xC0) break
                pos++
                repeat(l) { if (pos < dns.size) sb.append(dns[pos++].toInt().toChar()) }
                sb.append('.')
            }
            sb.toString().trimEnd('.')
        }.getOrDefault("")
    }

    // ── Domain matching ───────────────────────────────────────────────────────

    /**
     * Priority (user rules always win over EasyList):
     *   BLACKLIST → user ALLOW > EasyList @@ allow > user BLOCK > EasyList || block > default allow
     *   WHITELIST → user BLOCK > user ALLOW > default block  (EasyList redundant — already max-restriction)
     * cachedRules is already pre-filtered to isEnabled.
     */
    private fun isDomainBlocked(domain: String): Boolean {
        val lower = domain.lowercase()

        val hasAllowMatch = cachedRules
            .filter { it.action == RuleAction.ALLOW }
            .any { matchesDomain(lower, it.pattern.lowercase(), it.matchType) }

        val hasBlockMatch = cachedRules
            .filter { it.action == RuleAction.BLOCK }
            .any { matchesDomain(lower, it.pattern.lowercase(), it.matchType) }

        // EasyList engine: true=block, false=@@allow, null=no match
        val easyList = FilterListRepo.engineFlow.value.isBlocked(lower)

        return when (_filterMode.value) {
            FilterMode.BLACKLIST -> when {
                hasAllowMatch -> false  // user ALLOW wins over everything
                easyList == false -> false  // EasyList @@ allow exception
                hasBlockMatch -> true   // user BLOCK
                easyList == true -> true   // EasyList || block
                else -> false  // default: allow in blacklist mode
            }

            FilterMode.WHITELIST -> when {
                hasBlockMatch -> true   // user BLOCK wins
                hasAllowMatch -> false  // user ALLOW
                else -> true   // default: block in whitelist mode
            }
        }
    }

    private fun matchesDomain(domain: String, pattern: String, type: MatchType): Boolean =
        when (type) {
            MatchType.EXACT -> domain == pattern
            MatchType.SUBDOMAIN -> domain == pattern || domain.endsWith(".$pattern")
            MatchType.CONTAINS -> domain.contains(pattern)
            MatchType.PREFIX -> domain.startsWith(pattern)
            MatchType.SUFFIX -> domain.endsWith(pattern)
            MatchType.WILDCARD -> {
                val regex = pattern.split("*")
                    .joinToString(".*") { Regex.escape(it) }
                Regex("^$regex$").matches(domain)
            }
        }

    // ── DNS forwarding ────────────────────────────────────────────────────────

    /**
     * Forwards via a protect()ed socket — critical to avoid routing the packet
     * back into the tunnel (infinite loop).
     */
    private fun forwardDns(payload: ByteArray): ByteArray? = runCatching {
        DatagramSocket().use { sock ->
            protect(sock)
            sock.soTimeout = 3_000
            sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(DNS_SERVER), DNS_PORT))
            val resp = ByteArray(4096)
            val dp = DatagramPacket(resp, resp.size)
            sock.receive(dp)
            resp.copyOf(dp.length)
        }
    }.getOrNull().also { if (it == null) Log.w(TAG, "DNS forward failed") }

    /** Flips QR=1 and RCODE=3 in the query header → minimal NXDOMAIN. */
    private fun buildNxdomain(q: ByteArray) = q.copyOf().also {
        if (it.size >= 4) {
            it[2] = (it[2].toInt() or 0x80).toByte()
            it[3] = ((it[3].toInt() and 0xF0) or 0x03).toByte()
        }
    }

    // ── IP / UDP packet builder ───────────────────────────────────────────────

    private fun buildIpUdpPacket(
        srcIp: ByteArray, srcPort: Int,
        dstIp: ByteArray, dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val ipLen = 20 + udpLen
        val pkt = ByteBuffer.allocate(ipLen).order(ByteOrder.BIG_ENDIAN)

        pkt.put(0x45.toByte()); pkt.put(0); pkt.putShort(ipLen.toShort())
        pkt.putShort(0); pkt.putShort(0x4000.toShort())
        pkt.put(64); pkt.put(17)
        pkt.putShort(0); pkt.put(srcIp); pkt.put(dstIp)
        pkt.putShort(10, checksum(pkt.array(), 0, 20).toShort())

        pkt.putShort(srcPort.toShort()); pkt.putShort(dstPort.toShort())
        pkt.putShort(udpLen.toShort()); pkt.putShort(0)

        pkt.put(payload)
        return pkt.array()
    }

    /** RFC 1071 one's-complement internet checksum. */
    private fun checksum(d: ByteArray, off: Int, len: Int): Int {
        var s = 0;
        var i = off
        while (i < off + len - 1) {
            s += ((d[i].toInt() and 0xFF) shl 8) or (d[i + 1].toInt() and 0xFF); i += 2
        }
        if (len % 2 != 0) s += (d[off + len - 1].toInt() and 0xFF) shl 8
        while (s ushr 16 != 0) s = (s and 0xFFFF) + (s ushr 16)
        return s.inv() and 0xFFFF
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun logConnection(db: AppDatabase, domain: String, blocked: Boolean) {
        serviceScope.launch {
            db.appDao().insertLog(
                ConnectionLog(packageName = "firewall", domain = domain, isBlocked = blocked)
            )
        }
    }

    // ── Notification ──────────────────────────────────────────────────────────
    //
    //  States:
    //   ACTIVE  — VPN tunnel running  → shows STOP  + CLOSE
    //   STANDBY — tunnel offline       → shows START + CLOSE
    //
    //  Dismissal rules:
    //   • setOngoing(true)   → swipe disabled on API < 34
    //   • setDeleteIntent    → if OS dismisses anyway (API 34+ swipe / clear-all),
    //                          ACTION_REPOST_NOTIF fires and immediately re-posts
    //   • ONLY valid removal path: CLOSE button → ACTION_CLOSE →
    //     stopVpn() + stopForeground(REMOVE) + stopSelf()
    // ─────────────────────────────────────────────────────────────────────────

    private fun buildNotification(running: Boolean): Notification {
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        // STOP / START toggle
        val togglePi = PendingIntent.getService(
            this, if (running) 0 else 1,
            Intent(this, VpnTrackerService::class.java).apply {
                action = if (running) ACTION_STOP_VPN else ACTION_START_VPN
            }, flag
        )

        // CLOSE — only valid notification dismissal path
        val closePi = PendingIntent.getService(
            this, 2,
            Intent(this, VpnTrackerService::class.java).apply { action = ACTION_CLOSE },
            flag
        )

        // Tap body → bring app to foreground
        val openAppPi = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }, flag
        )

        // Re-post if OS clears notification (API 34+ workaround)
        val repostPi = PendingIntent.getService(
            this, 98,
            Intent(this, VpnTrackerService::class.java).apply { action = ACTION_REPOST_NOTIF },
            flag
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (running) "ANDROWALL  //  ACTIVE" else "ANDROWALL  //  STANDBY")
            .setContentText(
                when {
                    running -> "DNS interception online"
                    noTargets -> "No apps enabled — open the app to pick targets"
                    needsConsent -> "VPN permission required — tap to open the app"
                    else -> "Engine offline tap START"
                }
            )
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)                       // disables swipe on API < 34
            .setContentIntent(openAppPi)
            .setDeleteIntent(repostPi)               // fires on any OS-level dismissal
            .addAction(
                if (running) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                if (running) "STOP" else "START",
                togglePi
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "CLOSE",
                closePi
            )
            .build()
    }

    /**
     * Single publish point for every surface that mirrors VPN state.
     * Notification and Quick Settings tile therefore can never drift: both
     * derive from [_isRunning] and both are re-emitted here on every transition
     * (app UI, notification action, tile tap, thread death).
     */
    private fun publishState(running: Boolean) {
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIF_ID, buildNotification(running))
        requestTileRefresh(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel(CHANNEL_ID, "AndroWall Firewall", NotificationManager.IMPORTANCE_LOW)
                .also { getSystemService(NotificationManager::class.java)?.createNotificationChannel(it) }
        }
    }
}
