package com.dzynova.netfusion.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dzynova.netfusion.AppContainer
import com.dzynova.netfusion.NetFusionApp
import com.dzynova.netfusion.R
import com.dzynova.netfusion.model.LinkIds
import com.dzynova.netfusion.net.AvailableLink
import com.dzynova.netfusion.ui.MainActivity
import com.dzynova.netfusion.vpn.AdaptiveSelector
import com.dzynova.netfusion.vpn.FlowKey
import com.dzynova.netfusion.vpn.RouteFamilies
import com.dzynova.netfusion.vpn.OutboundLink
import com.dzynova.netfusion.vpn.PacketSink
import com.dzynova.netfusion.vpn.RoutingCandidate
import com.dzynova.netfusion.vpn.RoutingPolicy
import com.dzynova.netfusion.vpn.RoutingStatus
import com.dzynova.netfusion.vpn.TrafficGate
import com.dzynova.netfusion.vpn.VpnConstants
import com.dzynova.netfusion.vpn.VpnForwarder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket

/**
 * Optional local VPN. Other apps' IPv4 and IPv6 TCP and UDP connections are terminated in user
 * space and relayed through outbound sockets bound to a link chosen by [RoutingPolicy].
 * Every flow stays on the link picked for it; there is no relay, no remote server, and
 * NetFusion's own package is excluded from the tunnel so downloads keep fusing both links.
 *
 * The service is started only by the Settings switch after Android's VPN consent prompt.
 * It is never started at boot, and it does not auto-start from [AppContainer].
 */
class FusionVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val selector = AdaptiveSelector { android.os.SystemClock.elapsedRealtime() }
    private val ipv6Selector = AdaptiveSelector { android.os.SystemClock.elapsedRealtime() }
    private val dnsSelector = AdaptiveSelector { android.os.SystemClock.elapsedRealtime() }
    private val notificationLock = Any()
    private var lastNotificationText: String? = null

    private var tun: ParcelFileDescriptor? = null
    private var forwarder: VpnForwarder? = null
    private var readerThread: Thread? = null
    private var starting = false

    @Volatile private var stopping = false

    private val container: AppContainer
        get() = (application as NetFusionApp).container

    override fun onCreate() {
        super.onCreate()
        createChannel()
        runCatching { container.links.setServiceActive(SERVICE_TAG, true) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            container.settings.setFusionRouting(false)
            container.setRoutingError(null)
            stopRouting()
            return START_NOT_STICKY
        }
        val promoted = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                },
            )
        }.isSuccess
        if (!promoted) {
            container.settings.setFusionRouting(false)
            container.setRoutingError(
                "Android did not allow Fusion Routing to run in the foreground.",
            )
            stopSelf()
            return START_NOT_STICKY
        }
        startIfNeeded()
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        container.settings.setFusionRouting(false)
        stopRouting()
        super.onRevoke()
    }

    override fun onDestroy() {
        cleanup()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        scope.cancel()
        super.onDestroy()
    }

    private fun startIfNeeded() {
        synchronized(lock) {
            if (starting || tun != null || stopping) return
            starting = true
        }
        scope.launch {
            try {
                container.ready.await()
                if (!stopping) establishTunnel()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                if (!stopping) failStart()
            } finally {
                synchronized(lock) { starting = false }
            }
        }
    }

    private fun establishTunnel() {
        val builder = Builder()
            .setSession("NetFusion Routing")
            .setMtu(VpnConstants.MTU)
            .addAddress("10.111.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:111::2", 128)
            .addRoute("::", 0)
            .addDnsServer(VpnConstants.DNS4)
            .addDnsServer(VpnConstants.DNS6)
        val apps = container.settings.settings.value.routingApps
        var added = 0
        for (name in apps.filterPackages(packageName)) {
            try {
                if (apps.includeOnly) builder.addAllowedApplication(name)
                else builder.addDisallowedApplication(name)
                added++
            } catch (missing: android.content.pm.PackageManager.NameNotFoundException) {
                if (name == packageName) throw missing
            }
        }
        if (!apps.canStart(added)) {
            if (!stopping) failStart("No selected apps are installed. Choose apps in Settings → Routing.")
            return
        }
        val descriptor = builder.establish() ?: error("Could not establish the local tunnel.")
        val input = FileInputStream(descriptor.fileDescriptor)
        val output = FileOutputStream(descriptor.fileDescriptor)
        val sink = object : PacketSink {
            override fun send(packet: ByteArray) {
                synchronized(output) {
                    runCatching { output.write(packet) }
                }
            }
        }
        val gate = ServiceTrafficGate(container)
        val newForwarder = VpnForwarder(sink, { selectLink(it) }, gate) { failed ->
            failed as ServiceLink
            selectLink(failed.key, failed.available.network.networkHandle)
        }
        synchronized(lock) {
            if (stopping) {
                runCatching { descriptor.close() }
                return
            }
            tun = descriptor
            forwarder = newForwarder
            readerThread = Thread(
                { readLoop(input, newForwarder) },
                "fusion-vpn-reader",
            ).also {
                it.isDaemon = true
                it.start()
            }
        }
        container.setRoutingActive(true)
        updateNotification()
        scope.launch {
            combine(
                container.links.links,
                container.settings.settings,
                container.ledger.today,
            ) { _, _, _ -> }.collect {
                synchronized(lock) { forwarder }?.dropUnusableLinks(gate::usable)
                updateNotification()
            }
        }
    }

    private fun readLoop(input: FileInputStream, activeForwarder: VpnForwarder) {
        val buffer = ByteArray(32_768)
        try {
            while (!stopping) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) activeForwarder.handlePacket(buffer, count)
            }
        } catch (_: IOException) {
            // Tunnel closed during shutdown or lost unexpectedly.
        } finally {
            if (!stopping) {
                Handler(Looper.getMainLooper()).post {
                    if (!stopping) {
                        container.settings.setFusionRouting(false)
                        container.setRoutingError(
                            "The local tunnel closed unexpectedly. Turn Fusion Routing on to try again.",
                        )
                        stopRouting()
                    }
                }
            }
        }
    }

    private fun selectLink(key: FlowKey, excludeHandle: Long? = null): OutboundLink? {
        if (stopping) return null
        val live = container.links.links.value
        val settingsNow = container.settings.settings.value
        val candidates = live.values
            .map { RoutingCandidate(it.id, it.isCellular) }
            .sortedBy { RoutingPolicy.priority(it.id) }
        val allowed = RoutingPolicy.candidates(
            candidates,
            settingsNow,
            container.ledger.bytesToday(LinkIds.CELLULAR),
        )
        val networks = allowed.mapNotNull { live[it.id] }
            .filter { RouteFamilies(it.hasIpv4, it.hasIpv6).supports(key) }
            .associateBy { it.network.networkHandle }
        // The virtual resolver can use either family. Keep its candidate set from
        // resetting the round-robin credits of native connections on mixed networks.
        val familySelector = when {
            key.virtualDns -> dnsSelector
            key.destination is Inet6Address -> ipv6Selector
            else -> selector
        }
        // Exclude only after policy filtering: a failed destination must not override BOOST.
        // Looking up a backup must not consume a turn or clear adaptive history.
        val handle = if (excludeHandle != null) {
            networks.keys.firstOrNull { it != excludeHandle }
        } else {
            familySelector.choose(networks.keys.toList(), settingsNow.adaptiveRouting)
        } ?: return null
        return ServiceLink(networks.getValue(handle), key, familySelector)
    }

    private fun stopRouting() {
        cleanup()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun failStart(message: String? = null) {
        container.settings.setFusionRouting(false)
        container.setRoutingError(
            message ?: "Fusion Routing could not open the local tunnel. Check that another VPN is not " +
                "active and try again.",
        )
        stopRouting()
    }

    private fun cleanup() {
        stopping = true
        val activeForwarder: VpnForwarder?
        val descriptor: ParcelFileDescriptor?
        val reader: Thread?
        synchronized(lock) {
            activeForwarder = forwarder
            forwarder = null
            descriptor = tun
            tun = null
            reader = readerThread
            readerThread = null
        }
        runCatching { activeForwarder?.closeAll() }
        runCatching { descriptor?.close() }
        reader?.interrupt()
        runCatching {
            container.setRoutingActive(false)
            container.setRoutingStarting(false)
            container.links.setServiceActive(SERVICE_TAG, false)
        }
    }

    private fun notificationText(): String {
        val live = container.links.links.value.values
        val candidates = live.map { RoutingCandidate(it.id, it.isCellular) }
        val labels = live.associate { it.id to it.label }
        return RoutingStatus.text(
            links = candidates,
            labels = labels,
            settings = container.settings.settings.value,
            cellularBytesToday = container.ledger.bytesToday(LinkIds.CELLULAR),
        )
    }

    private fun updateNotification() {
        if (stopping) return
        val text = notificationText()
        val changed = synchronized(notificationLock) {
            if (text == lastNotificationText) {
                false
            } else {
                lastNotificationText = text
                true
            }
        }
        if (!changed) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun buildNotification(text: String = notificationText()): android.app.Notification {
        synchronized(notificationLock) { lastNotificationText = text }
        val stopIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            Intent(this, FusionVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openApp = PendingIntent.getActivity(
            this,
            OPEN_REQUEST_CODE,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Fusion Routing")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Fusion Routing",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shown while Fusion Routing handles other apps' connections"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private class ServiceLink(
        val available: AvailableLink,
        val key: FlowKey,
        private val selector: AdaptiveSelector,
    ) : OutboundLink {
        override val id: String = available.id
        override val isCellular: Boolean = available.isCellular

        override fun reportConnect(durationMs: Long?) {
            selector.record(available.network.networkHandle, durationMs)
        }

        override fun reportTraffic(bytes: Long, durationMs: Long, failed: Boolean) {
            selector.recordTraffic(available.network.networkHandle, bytes, durationMs, failed)
        }

        override fun bind(socket: Socket) {
            available.network.bindSocket(socket)
        }

        override fun bind(socket: DatagramSocket) {
            available.network.bindSocket(socket)
        }

        override fun upstreamDns(): InetAddress {
            return RouteFamilies(available.hasIpv4, available.hasIpv6).resolver(
                available.properties?.dnsServers.orEmpty(), key.destination is Inet6Address,
            )
        }
    }

    private class ServiceTrafficGate(private val container: AppContainer) : TrafficGate {
        override fun usable(link: OutboundLink): Boolean {
            val serviceLink = link as? ServiceLink ?: return false
            val live = container.links.links.value[link.id] ?: return false
            if (live.network != serviceLink.available.network) return false
            if (!RouteFamilies(live.hasIpv4, live.hasIpv6).supports(serviceLink.key)) return false
            if (serviceLink.key.virtualDns && live !== serviceLink.available &&
                (live.properties?.dnsServers != serviceLink.available.properties?.dnsServers ||
                    live.hasIpv4 != serviceLink.available.hasIpv4 || live.hasIpv6 != serviceLink.available.hasIpv6)
            ) return false
            val settingsNow = container.settings.settings.value
            if (!settingsNow.isEnabled(link.id)) return false
            if (link.isCellular) {
                if (!settingsNow.cellularConsent) return false
                val budget = settingsNow.cellularDailyBudgetBytes
                if (budget != null && container.ledger.bytesToday(LinkIds.CELLULAR) >= budget) {
                    return false
                }
            }
            return true
        }

        override fun charge(link: OutboundLink, bytes: Int, upload: Boolean): Boolean {
            if (bytes <= 0) return usable(link)
            if (!usable(link)) return false
            val settingsNow = container.settings.settings.value
            container.speedLimiter.acquireBlocking(settingsNow, link.id, bytes)
            if (Thread.currentThread().isInterrupted || !usable(link)) return false
            val live = container.settings.settings.value
            val budget = if (link.isCellular) live.cellularDailyBudgetBytes else null
            return container.ledger.tryCharge(link.id, bytes.toLong(), budget, upload)
        }
    }

    companion object {
        private const val CHANNEL_ID = "routing"
        private const val NOTIFICATION_ID = 0x4F56
        private const val STOP_REQUEST_CODE = 0x4F57
        private const val OPEN_REQUEST_CODE = 0x4F58
        private const val SERVICE_TAG = "routing"

        const val ACTION_STOP = "com.dzynova.netfusion.action.STOP_ROUTING"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FusionVpnService::class.java),
            )
        }

        @SuppressLint("ImplicitSamInstance")
        fun stop(context: Context) {
            context.stopService(Intent(context, FusionVpnService::class.java))
        }
    }
}
