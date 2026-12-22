package com.dzynova.netfusion.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.dzynova.netfusion.model.LinkIds
import com.dzynova.netfusion.model.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.io.IOException

/**
 * A live Network with an OkHttpClient whose raw sockets are bound to it.
 *
 * The three things that must all be right for a chunk to actually leave over this link:
 *  1. socketFactory = network.socketFactory (binds the socket fd)
 *  2. dns = a resolver that asks this network (otherwise lookups leak to the default link)
 *  3. proxy = NO_PROXY (otherwise the system proxy re-routes the request)
 */
data class AvailableLink(
    val id: String,
    val label: String,
    val transport: Transport,
    val network: Network,
    val metered: Boolean,
    val validated: Boolean,
    val downKbps: Int,
    val upKbps: Int,
    val client: OkHttpClient,
    val properties: LinkProperties? = null,
) {
    val isCellular: Boolean get() = transport == Transport.CELLULAR
    // Wait for Android's route snapshot before choosing a relay or upstream resolver.
    val hasIpv4 = properties?.routes?.any { it.isDefaultRoute && it.destination.address is Inet4Address } == true
    val hasIpv6 = properties != null &&
        properties.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address } &&
        properties.linkAddresses.any { it.address is Inet6Address && !it.address.isLinkLocalAddress }
}

private class NetworkDns(private val network: Network) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        network.getAllByName(hostname).toList()
}

internal fun buildLinkClient(network: Network): OkHttpClient =
    OkHttpClient.Builder()
        .socketFactory(network.socketFactory)
        .dns(NetworkDns(network))
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(8, 30, TimeUnit.SECONDS))
        // Validate every redirect hop before following it. Without this, a server the
        // user points us at could bounce a bound-network request onto loopback, the LAN,
        // or a link-local address (application-bound SSRF), or silently walk an https
        // URL down to http.
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().tag(RedirectState::class.java, RedirectState()).build())
        }
        .addNetworkInterceptor(redirectGuard)
        .build()

private class RedirectState(val requests: AtomicInteger = AtomicInteger())

/**
 * Rejects a redirect whose target is not an http(s) URL on a public host. Runs once per
 * network response, before OkHttp follows the next hop.
 */
private val redirectGuard = Interceptor { chain ->
    val initial = chain.call().request().url
    var request = chain.request()
    val redirected = request.tag(RedirectState::class.java)?.requests?.getAndIncrement()?.let { it > 0 }
        ?: (initial != request.url)
    if (redirected && chain.connection()?.route()?.socketAddress?.address?.let(::isPrivateAddress) == true) {
        throw IOException("The server redirected to a private network address, which is not allowed.")
    }
    if (initial.scheme != request.url.scheme || initial.host != request.url.host || initial.port != request.url.port) {
        request = request.newBuilder().removeHeader("Cookie").removeHeader("Authorization")
            .removeHeader("Proxy-Authorization").removeHeader("Referer").build()
    }
    val response = chain.proceed(request)
    if (!response.isRedirect) {
        response
    } else {
        val location = response.header("Location")
        val target = location?.let { runCatching { response.request.url.resolve(it) }.getOrNull() }
        val dns = chain.connection()?.route()?.address?.dns ?: Dns.SYSTEM
        val rejection = redirectRejection(target, dns, response.request.url)
        rejection?.let {
            response.close()
            throw IOException(it)
        }
        response
    }
}

/**
 * Why [target] must not be followed, or null when it is a safe public http(s) address.
 *
 * The private-address check applies to both schemes: an `https` redirect to a loopback or
 * LAN address is the same application-bound SSRF as a cleartext one. Blocking when *any*
 * resolved address is private keeps a mixed public/private DNS answer from slipping a
 * rebinding request through to an internal service.
 */
internal fun redirectRejection(target: HttpUrl?, dns: Dns = Dns.SYSTEM, source: HttpUrl? = null): String? {
    val scheme = target?.scheme?.lowercase()
    if (target == null || (scheme != "http" && scheme != "https")) {
        return "The server redirected to an address that is not a valid download link."
    }
    if (source?.isHttps == true && !target.isHttps) {
        return "The server redirected from HTTPS to an insecure HTTP address."
    }
    val addresses = runCatching { dns.lookup(target.host) }
        .getOrDefault(emptyList())
    if (addresses.isEmpty() || addresses.any { isPrivateAddress(it) }) {
        return "The server redirected to a private network address, which is not allowed."
    }
    return null
}

private fun isPrivateAddress(address: InetAddress): Boolean =
    address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isAnyLocalAddress ||
        address.isMulticastAddress ||
        // IPv4-mapped IPv6 and unique-local IPv6 (fc00::/7) are not public either.
        address.hostAddress?.startsWith("::ffff:") == true ||
        address.hostAddress?.startsWith("fc") == true ||
        address.hostAddress?.startsWith("fd") == true

/**
 * Owns the set of networks the app is allowed to use.
 *
 * Wi-Fi and Ethernet are registered passively: the system brings them up, we only observe.
 * Cellular is different. When Wi-Fi is the default network Android normally tears the
 * cellular data connection down; an outstanding requestNetwork(cellular) is what keeps it
 * alive, which is exactly the mechanism Speedify and friends rely on. We therefore only
 * hold that request while the user has enabled fusion assist, or while Wi-Fi is absent
 * (in which case the request is how we get a bindable cellular handle at all).
 */
class LinkProvider(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _links = MutableStateFlow<Map<String, AvailableLink>>(emptyMap())
    val links: StateFlow<Map<String, AvailableLink>> = _links.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val clients = HashMap<Network, OkHttpClient>()
    private val passiveCallbacks = HashMap<String, ConnectivityManager.NetworkCallback>()

    @Volatile private var started = false
    @Volatile private var cellularAssist = false
    @Volatile private var cellularRequested = false
    @Volatile private var appForeground = false
    private val activeServiceTags = mutableSetOf<String>()
    @Volatile private var serviceActive = false
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null
    private var retryJob: Job? = null
    private var retryCount = 0

    /** True when the process may call requestNetwork: resumed activity, running FGS,
     * or cellular is the only link (no fixed link to fall back to). */
    private fun isEligibleToRequest(): Boolean =
        appForeground || serviceActive || !hasFixedLink()

    fun start() {
        if (started) return
        started = true
        registerPassive(Transport.WIFI, LinkIds.WIFI, "Wi-Fi")
        registerPassive(Transport.ETHERNET, LinkIds.ETHERNET, "Ethernet")
        reconcileCellular()
    }

    fun stop() {
        started = false
        passiveCallbacks.values.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
        passiveCallbacks.clear()
        releaseCellular()
        clients.values.forEach(::shutdownClient)
        clients.clear()
        _links.value = emptyMap()
    }

    fun setCellularAssist(enabled: Boolean) {
        if (cellularAssist == enabled) return
        cellularAssist = enabled
        retryCount = 0
        _error.value = null
        if (started) reconcileCellular()
    }

    fun setAppForeground(active: Boolean) {
        if (appForeground == active) return
        appForeground = active
        if (active && started) reconcileCellular()
    }

    fun setServiceActive(active: Boolean) = setServiceActive("default", active)

    /**
     * Foreground services register independently so stopping the download service does
     * not drop the cellular hold while Fusion Routing is still running (or vice versa).
     */
    fun setServiceActive(tag: String, active: Boolean) {
        val anyActive = synchronized(activeServiceTags) {
            if (active) activeServiceTags.add(tag) else activeServiceTags.remove(tag)
            val next = activeServiceTags.isNotEmpty()
            if (serviceActive == next) return
            serviceActive = next
            next
        }
        if (anyActive && started) reconcileCellular()
    }

    /** Best available client for probing a URL before a task is created. */
    fun bestClient(): OkHttpClient? {
        val current = _links.value.values
        return current.firstOrNull { it.id == LinkIds.WIFI }?.client
            ?: current.firstOrNull { it.id == LinkIds.CELLULAR }?.client
            ?: current.firstOrNull()?.client
    }

    private fun registerPassive(transport: Transport, id: String, label: String) {
        val request = NetworkRequest.Builder()
            .addTransportType(transport.toNetworkTransport())
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = publish(id, label, transport, network, null)

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                publish(id, label, transport, network, caps)

            override fun onLost(network: Network) = remove(id, network)

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) =
                updateProperties(id, network, properties)
        }

        passiveCallbacks[id] = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure { if (id == LinkIds.WIFI) _error.value = "Could not observe Wi-Fi networks." }
    }

    private fun updateProperties(id: String, network: Network, properties: LinkProperties) {
        _links.update { current ->
            val link = current[id]
            if (link?.network != network) current else current + (id to link.copy(properties = properties))
        }
    }

    private fun publish(
        id: String,
        label: String,
        transport: Transport,
        network: Network,
        caps: NetworkCapabilities?,
    ) {
        val capabilities = caps ?: cm.getNetworkCapabilities(network) ?: return
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return

        val client = clients.getOrPut(network) { buildLinkClient(network) }
        val link = AvailableLink(
            id = id,
            label = label,
            transport = transport,
            network = network,
            metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            downKbps = capabilities.linkDownstreamBandwidthKbps.coerceAtLeast(0),
            upKbps = capabilities.linkUpstreamBandwidthKbps.coerceAtLeast(0),
            client = client,
            properties = _links.value[id]?.takeIf { it.network == network }?.properties,
        )
        _links.update { it + (id to link) }
        if (id == LinkIds.CELLULAR) _error.value = null
        if (id == LinkIds.WIFI) reconcileCellular()
    }

    private fun remove(id: String, network: Network) {
        _links.update { current -> if (current[id]?.network == network) current - id else current }
        clients.remove(network)?.let(::shutdownClient)
        if (id == LinkIds.WIFI || id == LinkIds.CELLULAR) reconcileCellular()
    }

    private fun hasFixedLink(): Boolean {
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /**
     * Cellular is only held on purpose. At startup Wi-Fi is often already the default link,
     * and briefly requesting cellular would wake the radio for no reason.
     */
    private fun shouldHoldCellular(): Boolean =
        cellularAssist || (_links.value[LinkIds.WIFI] == null && !hasFixedLink())

    private fun reconcileCellular() {
        if (!started) return
        val shouldHold = shouldHoldCellular()
        when {
            shouldHold && !cellularRequested && isEligibleToRequest() -> requestCellular()
            shouldHold && !cellularRequested -> {
                // Background (no FGS, fixed link present): Android 12+ rejects
                // requestNetwork from background processes. Defer until the app
                // becomes foreground or the service starts; no error is latched.
            }
            !shouldHold && cellularRequested -> {
                releaseCellular()
                if (!cellularAssist) _error.value = null
            }
            // Nothing is fused and Wi-Fi is up, so any earlier failure is noise.
            !cellularAssist && _links.value[LinkIds.CELLULAR] == null -> _error.value = null
        }
    }

    private fun requestCellular() {
        if (cellularRequested) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                retryCount = 0
                publish(LinkIds.CELLULAR, "Mobile data", Transport.CELLULAR, network, null)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                publish(LinkIds.CELLULAR, "Mobile data", Transport.CELLULAR, network, caps)

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) =
                updateProperties(LinkIds.CELLULAR, network, properties)

            override fun onLost(network: Network) {
                _links.update { it - LinkIds.CELLULAR }
                clients.remove(network)?.let(::shutdownClient)
                cellularRequested = false
                cellularCallback = null
                if (shouldHoldCellular()) scheduleRetry()
            }

            override fun onUnavailable() {
                cellularRequested = false
                cellularCallback = null
                if (cellularAssist) {
                    if (retryCount >= MAX_RETRIES) {
                        _error.value =
                            "This phone or carrier would not keep mobile data up while Wi-Fi is connected."
                    }
                }
                if (shouldHoldCellular()) scheduleRetry()
            }
        }

        cellularCallback = callback
        val registered = runCatching {
            cm.requestNetwork(request, callback)
            true
        }.getOrElse { t ->
            Log.w(TAG, "requestNetwork(CELLULAR) failed", t)
            false
        }
        cellularRequested = registered
        if (!registered) {
            cellularCallback = null
            // Transient / background rejections are recoverable: retry bounded,
            // and only latch the user-visible error once retries are exhausted.
            if (shouldHoldCellular()) {
                if (retryCount >= MAX_RETRIES && cellularAssist) {
                    _error.value = "Mobile data is not available to this app."
                }
                scheduleRetry()
            } else if (cellularAssist) {
                _error.value = "Mobile data is not available to this app."
            }
        }
    }

    private fun releaseCellular() {
        retryJob?.cancel()
        retryJob = null
        cellularCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        cellularCallback = null
        cellularRequested = false
        _links.update { it - LinkIds.CELLULAR }
    }

    private fun scheduleRetry() {
        if (retryCount >= MAX_RETRIES) return
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(RETRY_DELAY_MS)
            if (!started || !shouldHoldCellular()) return@launch
            if (!isEligibleToRequest()) {
                // Still background: wait for setAppForeground/setServiceActive to re-drive.
                return@launch
            }
            retryCount++
            cellularRequested = false
            requestCellular()
        }
    }

    private fun shutdownClient(client: OkHttpClient) {
        runCatching { client.connectionPool.evictAll() }
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    private fun Transport.toNetworkTransport(): Int = when (this) {
        Transport.WIFI -> NetworkCapabilities.TRANSPORT_WIFI
        Transport.CELLULAR -> NetworkCapabilities.TRANSPORT_CELLULAR
        Transport.ETHERNET -> NetworkCapabilities.TRANSPORT_ETHERNET
        Transport.OTHER -> NetworkCapabilities.TRANSPORT_VPN
    }

    private companion object {
        const val TAG = "LinkProvider"
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 8_000L
    }
}
