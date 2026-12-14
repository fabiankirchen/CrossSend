package com.crosssend.app.network

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import androidx.core.content.edit
import com.crosssend.app.CrossSendApp
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed class WifiConnectionState {
    object Disconnected : WifiConnectionState()
    object SearchingOnLan : WifiConnectionState()
    object ConnectingToAp : WifiConnectionState()
    data class ConnectedToCrossPointAp(val ip: String) : WifiConnectionState()
    data class ConnectedOnLocalNetwork(val ip: String) : WifiConnectionState()
    data class Error(val message: String) : WifiConnectionState()
}

data class DiscoveredReaderCandidate(
    val baseUrl: String,
    val displayName: String,
    val firmwareVersion: String? = null,
    val hardwareMac: String? = null,
    val wsPort: Int? = null
)

class CrossPointWifiManager(
    private val context: Context
) {
    private val tag = "CrossPointWifiManager"
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var boundNetwork: Network? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private val watchdogLock = Any()

    private val internetNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val wifiNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()

    @Volatile
    private var lastSuccessfulContactMs: Long = 0L
    @Volatile
    private var lastResumeDiscoveryMs: Long = 0L
    @Volatile
    private var resumeProbeJob: Job? = null
    @Volatile
    private var discoveryJob: Job? = null
    @Volatile
    private var isAppInForeground: Boolean = false
    private val unreachableProbeInFlight = AtomicBoolean(false)
    private val activeTransferCount = AtomicInteger(0)

    private val discoveredStatusCache = ConcurrentHashMap<String, DiscoveredReaderCandidate>()
    private val discoveredWsPorts = ConcurrentHashMap<String, Int>()
    private val _pendingDiscoveredReader = MutableStateFlow<DiscoveredReaderCandidate?>(null)
    val pendingDiscoveredReader: StateFlow<DiscoveredReaderCandidate?> = _pendingDiscoveredReader.asStateFlow()

    fun setAppInForeground(inForeground: Boolean) {
        isAppInForeground = inForeground
        if (!inForeground && !isTransferInProgress()) {
            stopReachabilityWatchdog()
        }
    }

    fun onTransferStarted() {
        activeTransferCount.incrementAndGet()
        lastSuccessfulContactMs = System.currentTimeMillis()
    }

    fun onTransferProgress() {
        lastSuccessfulContactMs = System.currentTimeMillis()
    }

    fun onTransferFinished() {
        activeTransferCount.updateAndGet { current -> if (current > 0) current - 1 else 0 }
        lastSuccessfulContactMs = System.currentTimeMillis()
    }

    fun isTransferInProgress(): Boolean {
        val syncActive = try {
            CrossSendApp.instance.syncManager.isSyncing.value
        } catch (_: Exception) {
            false
        }
        return activeTransferCount.get() > 0 || syncActive
    }

    val localDeviceBaseClient: okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        })
        .connectionPool(okhttp3.ConnectionPool(2, 15, TimeUnit.SECONDS))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .dns(LocalDeviceHostValidator.createLocalDeviceOnlyDns())
        .addInterceptor(LocalDeviceHostValidator.createLocalDeviceCleartextGuardInterceptor())
        .addNetworkInterceptor(LocalDeviceHostValidator.createLocalDeviceCleartextGuardInterceptor())
        .build()

    private val probeBaseClient: okhttp3.OkHttpClient = localDeviceBaseClient.newBuilder()
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 2
        })
        .connectTimeout(WATCHDOG_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(WATCHDOG_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val internetBaseClient: okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .dns(com.crosssend.app.converter.EInkImageOptimizer.ssrfSafeDns)
        .addInterceptor(com.crosssend.app.converter.EInkImageOptimizer.httpsOnlyInterceptor)
        .addInterceptor(com.crosssend.app.converter.EInkImageOptimizer.ssrfSafeInterceptor)
        .addNetworkInterceptor(com.crosssend.app.converter.EInkImageOptimizer.httpsOnlyInterceptor)
        .addNetworkInterceptor(com.crosssend.app.converter.EInkImageOptimizer.ssrfSafeInterceptor)
        .build()

    private data class SafeInternetClientKey(
        val connectTimeoutSeconds: Long,
        val readTimeoutSeconds: Long,
        val followRedirects: Boolean
    )

    private val internetClientLock = Any()
    @Volatile
    private var cachedInternetNetwork: Network? = null
    private val cachedInternetClients = HashMap<Long, okhttp3.OkHttpClient>()
    private val cachedSafeInternetClients = HashMap<SafeInternetClientKey, okhttp3.OkHttpClient>()

    @Volatile
    private var cachedApProbeNetwork: Network? = null
    @Volatile
    private var cachedApProbeClient: okhttp3.OkHttpClient? = null

    private val internetMonitorCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            super.onAvailable(network)
            if (network == boundNetwork) return
            try {
                connectivityManager.getNetworkCapabilities(network)?.let { caps ->
                    internetNetworks[network] = caps
                }
            } catch (_: SecurityException) {}
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            super.onCapabilitiesChanged(network, networkCapabilities)
            if (network == boundNetwork) return
            internetNetworks[network] = networkCapabilities
        }

        override fun onLost(network: Network) {
            super.onLost(network)
            internetNetworks.remove(network)
            internetBaseClient.connectionPool.evictAll()
        }
    }

    private val lanMonitorCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            super.onAvailable(network)
            if (network == boundNetwork) return
            try {
                connectivityManager.getNetworkCapabilities(network)?.let { caps ->
                    wifiNetworks[network] = caps
                }
            } catch (_: SecurityException) {}
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            super.onCapabilitiesChanged(network, networkCapabilities)
            if (network == boundNetwork) return
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifiNetworks[network] = networkCapabilities
            } else {
                wifiNetworks.remove(network)
                handleWifiTransportLossIfNeeded()
            }
        }

        override fun onLost(network: Network) {
            super.onLost(network)
            wifiNetworks.remove(network)
            if (network != boundNetwork) {
                handleWifiTransportLossIfNeeded()
            }
        }
    }

    private val _connectionState = MutableStateFlow<WifiConnectionState>(WifiConnectionState.Disconnected)
    val connectionState: StateFlow<WifiConnectionState> = _connectionState.asStateFlow()

    @Volatile
    var onDeviceConnected: (() -> Unit)? = null

    private fun notifyConnectedTransition(wasAlreadyConnected: Boolean) {
        if (!wasAlreadyConnected) {
            onDeviceConnected?.invoke()
        }
    }

    init {
        try {
            val internetRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            connectivityManager.registerNetworkCallback(internetRequest, internetMonitorCallback)
        } catch (e: SecurityException) {
            SafeLogger.w(tag, "Unable to register internet monitor callback", e)
        } catch (e: Exception) {
            SafeLogger.w(tag, "Internet monitor registration error", e)
        }

        try {
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(wifiRequest, lanMonitorCallback)
        } catch (e: SecurityException) {
            SafeLogger.w(tag, "Unable to register LAN Wi-Fi monitor callback", e)
        } catch (e: Exception) {
            SafeLogger.w(tag, "LAN Wi-Fi monitor registration error", e)
        }
    }

    /**
     * Checks whether local network access is permitted (runtime permission on Android 17 / API 37+).
     */
    fun hasLocalNetworkPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 37) return true
        return context.checkSelfPermission(PERMISSION_ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
    }

    fun getApSsid(): String {
        return context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getString("wifi_ssid", "Cross") ?: "Cross"
    }

    fun setApSsid(ssid: String) {
        val clean = ssid.trim()
        context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .edit {
                putString("wifi_ssid", clean)
            }
    }

    fun getLanBaseUrl(): String {
        return context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getString("lan_base_url", "http://crosspoint.local") ?: "http://crosspoint.local"
    }

    fun setLanBaseUrl(url: String, markTrusted: Boolean = false): Boolean {
        if (url.isBlank()) {
            context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
                .edit {
                    remove("lan_base_url")
                }
            return true
        }
        val normalized = LocalDeviceHostValidator.normalizeLocalDeviceUrl(url)
        if (normalized == null) {
            SafeLogger.w(tag, "Rejected invalid or non-local LAN base URL")
            return false
        }
        context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .edit {
                putString("lan_base_url", normalized)
            }
        if (markTrusted) {
            markLanReaderIdentityTrusted(baseUrl = normalized, hardwareMac = null)
        }
        return true
    }

    private fun getTrustedLanIdentities(): Set<String> {
        return context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getStringSet(PREF_TRUSTED_LAN_IDENTITIES, emptySet())
            .orEmpty()
    }

    internal fun isActiveApEndpoint(baseUrl: String): Boolean {
        if (boundNetwork == null) return false
        return isApGatewayHost(baseUrl)
    }

    internal fun isApGatewayHost(baseUrl: String): Boolean {
        val trimmed = baseUrl.trim()
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val host = try {
            java.net.URI(withScheme).host?.lowercase(Locale.ROOT)?.removeSurrounding("[", "]")
        } catch (_: Exception) {
            null
        } ?: return false
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        return octets[0] == 192 && octets[1] == 168 && octets[2] == 4 && octets[3] in 1..254
    }

    fun markLanReaderIdentityTrusted(baseUrl: String? = null, hardwareMac: String? = null) {
        val prefs = context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
        val updated = prefs.getStringSet(PREF_TRUSTED_LAN_IDENTITIES, emptySet()).orEmpty().toMutableSet()
        val cleanUrl = baseUrl?.trim()?.trimEnd('/')?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val cleanMac = hardwareMac?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        if (cleanUrl != null && cleanMac != null) {
            // Pin (url -> mac) pair and drop any prior MAC binding for this URL
            updated.removeAll { it.startsWith("bind:$cleanUrl|") }
            updated.add("bind:$cleanUrl|$cleanMac")
            updated.remove("url:$cleanUrl")
        } else if (cleanUrl != null) {
            updated.add("url:$cleanUrl")
        }
        if (updated.isNotEmpty()) {
            prefs.edit { putStringSet(PREF_TRUSTED_LAN_IDENTITIES, updated) }
        }
    }

    fun isTrustedReader(baseUrl: String, hardwareMac: String? = null): Boolean {
        val cleanUrl = baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
        if (isActiveApEndpoint(cleanUrl)) return true
        val cached = discoveredStatusCache[baseUrl.trim().trimEnd('/')]
        val effectiveMac = (hardwareMac ?: cached?.hardwareMac)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val trusted = getTrustedLanIdentities()
        val pinnedForUrl = trusted.filter { it.startsWith("bind:$cleanUrl|") }
        if (pinnedForUrl.isNotEmpty()) {
            // Require exact MAC match whenever a MAC was previously pinned for this URL
            return effectiveMac != null && "bind:$cleanUrl|$effectiveMac" in pinnedForUrl
        }
        if ("url:$cleanUrl" in trusted) {
            return true
        }
        return false
    }

    fun trustAndConnectDiscoveredReader(candidate: DiscoveredReaderCandidate, webDavClient: WebDavClient) {
        markLanReaderIdentityTrusted(baseUrl = candidate.baseUrl, hardwareMac = candidate.hardwareMac)
        _pendingDiscoveredReader.value = null
        applyDetectedConnection(candidate.baseUrl, webDavClient, forceTrust = true)
    }

    fun dismissDiscoveredReader() {
        _pendingDiscoveredReader.value = null
    }

    fun getDiscoveredWsPort(baseUrl: String): Int? {
        val clean = baseUrl.trim().trimEnd('/')
        return discoveredWsPorts[clean] ?: try {
            val uri = java.net.URI(clean)
            val origin = buildString {
                append(uri.scheme ?: "http")
                append("://")
                append(uri.host ?: return null)
                if (uri.port != -1) append(":${uri.port}")
            }
            discoveredWsPorts[origin]
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Connects specifically to the CrossPoint/CrossPlay Access Point (supporting forks and custom SSIDs).
     * Uses Android's WifiNetworkSpecifier without requiring Internet validation!
     */
    fun connectToCrossPointAp(
        ssid: String = getApSsid(),
        defaultIp: String = "192.168.4.1"
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            _connectionState.value = WifiConnectionState.Error(
                context.getString(com.crosssend.app.R.string.wifi_error_android_10)
            )
            return
        }
        if (!hasLocalNetworkPermission()) {
            _connectionState.value = WifiConnectionState.Error(
                context.getString(com.crosssend.app.R.string.wifi_error_local_network_permission)
            )
            return
        }

        // Release any existing connection first
        disconnectFromAp()

        val savedFamily = context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
            .getString("firmware_family", null)
        val candidatePrefix = when {
            ssid != "Cross" && ssid.isNotBlank() -> ssid
            savedFamily?.equals("CrossInk", ignoreCase = true) == true -> "CrossInk"
            savedFamily?.equals("PapyriX", ignoreCase = true) == true -> "PapyriX"
            savedFamily?.equals("CrossMux", ignoreCase = true) == true -> "CrossMux"
            savedFamily?.equals("Snapix", ignoreCase = true) == true -> "Snapix"
            savedFamily?.equals("INX", ignoreCase = true) == true -> "INX"
            else -> "Cross"
        }
        val effectiveSsid = candidatePrefix.trim().ifBlank { "Cross" }
        _connectionState.value = WifiConnectionState.ConnectingToAp
        SafeLogger.d(tag, "Requesting connection to CrossPoint AP Wi-Fi network")

        try {
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsidPattern(PatternMatcher(effectiveSsid, PatternMatcher.PATTERN_PREFIX))
                .build()

            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                // Remove INTERNET capability so Android knows it is an IoT device without WAN
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    super.onAvailable(network)
                    SafeLogger.d(tag, "Connected to CrossPoint AP")
                    boundNetwork = network

                    // Explicitly unbind process so mobile data/WAN stays available for external internet
                    // (Adobe/ContentReserve relay, plugin downloads, article parsing),
                    // while WebDavClient and DeviceClient route explicitly via boundNetwork.socketFactory.
                    try {
                        connectivityManager.bindProcessToNetwork(null)
                    } catch (e: Exception) {
                        SafeLogger.w(tag, "bindProcessToNetwork(null) notice", e)
                    }

                    val gatewayIp = resolveHotspotGatewayIp(network, defaultIp)
                    try {
                        CrossSendApp.instance.webDavClient.updateBaseUrl("http://$gatewayIp")
                    } catch (_: Exception) {}

                    val wasConnected = isConnected()
                    _connectionState.value = WifiConnectionState.ConnectedToCrossPointAp(gatewayIp)
                    startReachabilityWatchdog()
                    notifyConnectedTransition(wasConnected)
                }

                override fun onLost(network: Network) {
                    super.onLost(network)
                    SafeLogger.d(tag, "CrossPoint AP network lost.")
                    stopReachabilityWatchdog()
                    unbindProcess()
                    _connectionState.value = WifiConnectionState.Disconnected
                }

                override fun onUnavailable() {
                    super.onUnavailable()
                    SafeLogger.w(tag, "CrossPoint AP connection was cancelled or unavailable.")
                    stopReachabilityWatchdog()
                    unbindProcess()
                    _connectionState.value = WifiConnectionState.Disconnected
                }
            }

            activeCallback = callback
            connectivityManager.requestNetwork(request, callback, 15_000)

        } catch (e: Exception) {
            SafeLogger.e(tag, "Failed to request CrossPoint AP network", e)
            stopReachabilityWatchdog()
            _connectionState.value = WifiConnectionState.Error(context.getString(com.crosssend.app.R.string.wifi_error_connection))
        }
    }

    /**
     * Cancels any active connection attempt (Hotspot or LAN discovery) and resets to Disconnected.
     */
    fun cancelConnectionAttempt() {
        discoveryJob?.cancel()
        discoveryJob = null
        disconnectFromAp()
    }

    /**
     * Disconnects from the CrossPoint AP and restores normal network routing.
     */
    fun disconnectFromAp() {
        stopReachabilityWatchdog()
        activeCallback?.let { callback ->
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                SafeLogger.w(tag, "Error unregistering network callback", e)
            }
            activeCallback = null
        }
        unbindProcess()
        _connectionState.value = WifiConnectionState.Disconnected
    }

    private fun unbindProcess() {
        try {
            connectivityManager.bindProcessToNetwork(null)
        } catch (_: Exception) {}
        boundNetwork = null
        cachedApProbeNetwork = null
        cachedApProbeClient = null
    }

    private fun resolveActiveWifiNetwork(): Network? {
        val active = try { connectivityManager.activeNetwork } catch (_: Exception) { null }
        val activeCaps = active?.let {
            try { connectivityManager.getNetworkCapabilities(it) } catch (_: Exception) { null }
        }
        if (active != null && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return active
        }
        return wifiNetworks.keys.firstOrNull()
    }

    /**
     * Returns the dedicated Network object for the reader AP if currently connected
     * or if the device is communicating with the 192.168.4.x hotspot subnet.
     */
    fun getApNetwork(): Network? {
        boundNetwork?.let { return it }
        val state = _connectionState.value
        val isHotspotTarget = state is WifiConnectionState.ConnectedToCrossPointAp ||
            (state is WifiConnectionState.ConnectedOnLocalNetwork && state.ip.contains("192.168.4."))
        if (isHotspotTarget || isPhoneOnHotspotSubnet()) {
            return resolveActiveWifiNetwork()
        }
        return null
    }

    /**
     * Finds an active network with verified INTERNET capability (e.g. Mobile Data or WAN Wi-Fi).
     * Used to route relay calls and external downloads while connected to the offline reader AP.
     */
    fun getInternetNetwork(): Network? {
        val cm = connectivityManager
        // 1. Check active default network first if it's not the AP network
        val active = cm.activeNetwork
        if (active != null && active != boundNetwork) {
            val caps = cm.getNetworkCapabilities(active) ?: internetNetworks[active]
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            ) {
                return active
            }
        }

        // 2. Scan tracked internet-capable networks (avoids deprecated ConnectivityManager.allNetworks)
        var fallbackInternet: Network? = null
        for ((net, cachedCaps) in internetNetworks) {
            if (net == boundNetwork) continue
            val caps = cm.getNetworkCapabilities(net) ?: cachedCaps
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            ) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return net
                }
                if (fallbackInternet == null) {
                    fallbackInternet = net
                }
            }
        }
        return fallbackInternet
    }

    private fun resolveExplicitApBypassNetwork(): Network? {
        if (boundNetwork == null && getApNetwork() == null) {
            return null
        }
        val cm = connectivityManager
        val active = cm.activeNetwork
        var activeVpnPresent = false
        var validatedVpnNetwork: Network? = null
        var nonVpnActiveCandidate: Network? = null

        if (active != null && active != boundNetwork) {
            val caps = cm.getNetworkCapabilities(active) ?: internetNetworks[active]
            if (caps != null) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    activeVpnPresent = true
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ) {
                        validatedVpnNetwork = active
                    }
                } else if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                ) {
                    nonVpnActiveCandidate = active
                }
            }
        }

        // Scan all tracked networks for TRANSPORT_VPN before allowing any non-VPN bypass.
        for ((net, cachedCaps) in internetNetworks) {
            if (net == boundNetwork) continue
            val caps = cm.getNetworkCapabilities(net) ?: cachedCaps
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                activeVpnPresent = true
                if (validatedVpnNetwork == null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) {
                    validatedVpnNetwork = net
                }
            }
        }

        if (validatedVpnNetwork != null) {
            return validatedVpnNetwork
        }

        // Never silently bypass an active VPN unless the user explicitly opted in
        val allowBypass = try {
            CrossSendApp.instance.settingsRepository.settings.value.allowVpnBypassInApMode
        } catch (_: Exception) {
            false
        }
        if (activeVpnPresent && !allowBypass) {
            return null
        }

        if (nonVpnActiveCandidate != null) {
            return nonVpnActiveCandidate
        }

        var fallbackInternet: Network? = null
        for ((net, cachedCaps) in internetNetworks) {
            if (net == boundNetwork) continue
            val caps = cm.getNetworkCapabilities(net) ?: cachedCaps
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return net
                }
                if (fallbackInternet == null) {
                    fallbackInternet = net
                }
            }
        }
        return fallbackInternet
    }

    /**
     * Returns a cached OkHttpClient explicitly bound to the phone's internet network (Cellular/WAN)
     * when connected to the offline reader AP, sharing the ConnectionPool and Dispatcher of [internetBaseClient].
     */
    fun getInternetOkHttpClient(timeoutSeconds: Long = 15): okhttp3.OkHttpClient {
        val internetNet = resolveExplicitApBypassNetwork()
        synchronized(internetClientLock) {
            if (internetNet != cachedInternetNetwork) {
                cachedInternetClients.clear()
                cachedSafeInternetClients.clear()
                cachedInternetNetwork = internetNet
                internetBaseClient.connectionPool.evictAll()
            }
            if (internetNet == null && timeoutSeconds == 15L) {
                return internetBaseClient
            }
            return cachedInternetClients.getOrPut(timeoutSeconds) {
                buildInternetOkHttpClientBuilder(timeoutSeconds, internetNet).build()
            }
        }
    }

    /**
     * Returns a cached SSRF-hardened, HTTPS-only OkHttpClient bound to the phone's internet network
     * when connected to the offline reader AP, sharing the ConnectionPool and Dispatcher of [internetBaseClient].
     */
    fun getSafeInternetClient(
        connectTimeoutSeconds: Long = 15,
        readTimeoutSeconds: Long = connectTimeoutSeconds,
        followRedirects: Boolean = true,
        extraNetworkInterceptor: okhttp3.Interceptor? = null
    ): okhttp3.OkHttpClient {
        val internetNet = resolveExplicitApBypassNetwork()
        val key = SafeInternetClientKey(
            connectTimeoutSeconds = connectTimeoutSeconds,
            readTimeoutSeconds = readTimeoutSeconds,
            followRedirects = followRedirects
        )
        val cachedBase = synchronized(internetClientLock) {
            if (internetNet != cachedInternetNetwork) {
                cachedInternetClients.clear()
                cachedSafeInternetClients.clear()
                cachedInternetNetwork = internetNet
                internetBaseClient.connectionPool.evictAll()
            }
            cachedSafeInternetClients.getOrPut(key) {
                val baseClient = if (internetNet == null && connectTimeoutSeconds == 15L) {
                    internetBaseClient
                } else {
                    cachedInternetClients.getOrPut(connectTimeoutSeconds) {
                        buildInternetOkHttpClientBuilder(connectTimeoutSeconds, internetNet).build()
                    }
                }
                baseClient.newBuilder()
                    .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                    .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                    .followRedirects(followRedirects)
                    .followSslRedirects(followRedirects)
                    .build()
            }
        }
        return if (extraNetworkInterceptor != null) {
            cachedBase.newBuilder()
                .addNetworkInterceptor(extraNetworkInterceptor)
                .build()
        } else {
            cachedBase
        }
    }

    /**
     * Creates an OkHttpClient.Builder explicitly bound to the phone's internet network (Cellular/WAN),
     * completely bypassing the CrossPoint AP captive portal, with DNS-level SSRF protection
     * and strict HTTPS enforcement for external internet traffic.
     */
    fun getInternetOkHttpClientBuilder(timeoutSeconds: Long = 15): okhttp3.OkHttpClient.Builder {
        return buildInternetOkHttpClientBuilder(timeoutSeconds, resolveExplicitApBypassNetwork())
    }

    private fun buildInternetOkHttpClientBuilder(
        timeoutSeconds: Long,
        internetNet: Network?
    ): okhttp3.OkHttpClient.Builder {
        val builder = internetBaseClient.newBuilder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        if (internetNet != null) {
            builder.socketFactory(internetNet.socketFactory)
            builder.dns(com.crosssend.app.converter.EInkImageOptimizer.wrapWithSafeDns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return internetNet.getAllByName(hostname).toList()
                }
            }))
        }
        return builder
    }

    fun applyDetectedConnection(
        detectedUrl: String,
        webDavClient: WebDavClient,
        forceTrust: Boolean = false
    ): Boolean {
        val cleanUrl = detectedUrl.trim().trimEnd('/')
        if (isActiveApEndpoint(cleanUrl)) {
            discoveredWsPorts[cleanUrl]?.let { webDavClient.setWebSocketPort(cleanUrl, it) }
            webDavClient.updateBaseUrl(cleanUrl)
            setConnectedToHotspot(cleanUrl.substringAfter("://").substringBefore('/'))
            _pendingDiscoveredReader.value = null
            return true
        }
        val cached = discoveredStatusCache[cleanUrl]
        if (!forceTrust && !isTrustedReader(cleanUrl, cached?.hardwareMac)) {
            val candidate = cached ?: DiscoveredReaderCandidate(
                baseUrl = cleanUrl,
                displayName = cleanUrl.removePrefix("http://").removePrefix("https://"),
                firmwareVersion = null,
                hardwareMac = null,
                wsPort = discoveredWsPorts[cleanUrl]
            )
            SafeLogger.w(tag, "Untrusted LAN reader discovered at ${SafeLogger.redactUrl(cleanUrl)}; awaiting user confirmation")
            _pendingDiscoveredReader.value = candidate
            return false
        }
        if (forceTrust) {
            markLanReaderIdentityTrusted(baseUrl = cleanUrl, hardwareMac = cached?.hardwareMac)
        }
        _pendingDiscoveredReader.value = null
        if (boundNetwork != null || activeCallback != null) {
            disconnectFromAp()
        }
        discoveredWsPorts[cleanUrl]?.let { webDavClient.setWebSocketPort(cleanUrl, it) }
        webDavClient.updateBaseUrl(cleanUrl)
        setConnectedOnLan(cleanUrl)
        return true
    }

    /**
     * Mark as connected via existing local network (e.g. Home Wi-Fi or Phone Hotspot)
     * If not on the hotspot subnet (192.168.4.1), also preserves the LAN URL.
     */
    fun setConnectedOnLan(ipOrHost: String) {
        val wasConnected = isConnected()
        if (!ipOrHost.contains("192.168.4.")) {
            setLanBaseUrl(ipOrHost)
        }
        _connectionState.value = WifiConnectionState.ConnectedOnLocalNetwork(ipOrHost)
        startReachabilityWatchdog()
        notifyConnectedTransition(wasConnected)
    }

    private fun setConnectedToHotspot(ip: String = "192.168.4.1") {
        val wasConnected = isConnected()
        if (boundNetwork == null) {
            boundNetwork = resolveActiveWifiNetwork()
        }
        val resolvedIp = if (ip == "192.168.4.1") {
            resolveHotspotGatewayIp(boundNetwork, ip)
        } else {
            ip
        }
        _connectionState.value = WifiConnectionState.ConnectedToCrossPointAp(resolvedIp)
        startReachabilityWatchdog()
        notifyConnectedTransition(wasConnected)
    }

    private fun resolveHotspotGatewayIp(network: Network?, fallback: String = "192.168.4.1"): String {
        return try {
            val linkProps = network?.let { connectivityManager.getLinkProperties(it) }
            val gatewayAddr = linkProps?.routes
                ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                ?.gateway
            val gatewayIp = gatewayAddr?.hostAddress?.takeIf {
                LocalDeviceHostValidator.isAllowedLocalAddress(gatewayAddr)
            }
            gatewayIp ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun startReachabilityWatchdog() {
        synchronized(watchdogLock) {
            watchdogJob?.cancel()
            lastSuccessfulContactMs = System.currentTimeMillis()
            watchdogJob = scope.launch {
                var consecutiveFailures = 0
                while (isActive) {
                    delay(WATCHDOG_INTERVAL_MS)
                    if (!isAppInForeground || isTransferInProgress() || System.currentTimeMillis() - lastSuccessfulContactMs < WATCHDOG_INTERVAL_MS) {
                        consecutiveFailures = 0
                        if (!isAppInForeground && !isTransferInProgress()) {
                            break
                        }
                        continue
                    }

                    val state = _connectionState.value
                    val (targetUrl, apNet) = when (state) {
                        is WifiConnectionState.ConnectedToCrossPointAp -> "http://${state.ip}" to getApNetwork()
                        is WifiConnectionState.ConnectedOnLocalNetwork -> {
                            val net = if (state.ip.contains("192.168.4.")) getApNetwork() else null
                            normalizeHttpUrl(state.ip) to net
                        }
                        else -> break
                    }

                    if (state is WifiConnectionState.ConnectedToCrossPointAp && apNet == null && !isPhoneOnHotspotSubnet()) {
                        transitionToDisconnected(state)
                        break
                    }

                    val reachable = probeStatusEndpoint(targetUrl, apNet, WATCHDOG_PROBE_TIMEOUT_MS)
                    if (reachable) {
                        consecutiveFailures = 0
                        lastSuccessfulContactMs = System.currentTimeMillis()
                    } else if (isTransferInProgress() || System.currentTimeMillis() - lastSuccessfulContactMs < WATCHDOG_INTERVAL_MS) {
                        consecutiveFailures = 0
                    } else {
                        consecutiveFailures++
                        SafeLogger.d(tag, "Watchdog probe failed ($consecutiveFailures/$WATCHDOG_MAX_FAILURES) for ${SafeLogger.redactUrl(targetUrl)}")
                        if (consecutiveFailures >= WATCHDOG_MAX_FAILURES) {
                            SafeLogger.w(tag, "Watchdog lost reachability to ${SafeLogger.redactUrl(targetUrl)}; transitioning to Disconnected")
                            transitionToDisconnected(state)
                            break
                        }
                    }
                }
            }
        }
    }

    private fun startReachabilityWatchdogIfIdle() {
        synchronized(watchdogLock) {
            if (watchdogJob?.isActive != true && isConnected()) {
                startReachabilityWatchdog()
            }
        }
    }

    private fun stopReachabilityWatchdog() {
        synchronized(watchdogLock) {
            watchdogJob?.cancel()
            watchdogJob = null
        }
    }

    private fun handleWifiTransportLossIfNeeded() {
        val state = _connectionState.value
        if (state !is WifiConnectionState.ConnectedOnLocalNetwork) return
        if (wifiNetworks.isNotEmpty()) return

        val activeCaps = try {
            connectivityManager.activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        } catch (_: Exception) {
            null
        }
        if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return

        if (state.ip.contains("192.168.4.") && isPhoneOnHotspotSubnet()) {
            reportDeviceUnreachable()
            return
        }

        SafeLogger.d(tag, "Wi-Fi transport lost; transitioning ConnectedOnLocalNetwork -> Disconnected")
        stopReachabilityWatchdog()
        _connectionState.value = WifiConnectionState.Disconnected
    }

    private fun transitionToDisconnected(expectedState: WifiConnectionState? = null) {
        val current = _connectionState.value
        if (expectedState != null && current != expectedState) return
        if (current is WifiConnectionState.ConnectedToCrossPointAp) {
            disconnectFromAp()
        } else {
            stopReachabilityWatchdog()
            _connectionState.value = WifiConnectionState.Disconnected
        }
    }

    /**
     * Called by WebDavClient / CrossPointDeviceClient when a request fails with a connectivity exception
     * (ConnectException, UnknownHostException, NoRouteToHostException, SocketTimeoutException).
     * Verifies device reachability asynchronously and transitions stale connections to Disconnected.
     */
    fun reportDeviceUnreachable() {
        if (isTransferInProgress() || System.currentTimeMillis() - lastSuccessfulContactMs < UNREACHABLE_GRACE_MS) {
            return
        }
        val state = _connectionState.value
        if (state !is WifiConnectionState.ConnectedOnLocalNetwork &&
            state !is WifiConnectionState.ConnectedToCrossPointAp
        ) {
            return
        }
        if (!unreachableProbeInFlight.compareAndSet(false, true)) return

        scope.launch {
            try {
                if (isTransferInProgress() || System.currentTimeMillis() - lastSuccessfulContactMs < UNREACHABLE_GRACE_MS) {
                    return@launch
                }
                val current = _connectionState.value
                val (targetUrl, apNet) = when (current) {
                    is WifiConnectionState.ConnectedToCrossPointAp -> "http://${current.ip}" to getApNetwork()
                    is WifiConnectionState.ConnectedOnLocalNetwork -> {
                        val net = if (current.ip.contains("192.168.4.")) getApNetwork() else null
                        normalizeHttpUrl(current.ip) to net
                    }
                    else -> return@launch
                }
                if (current is WifiConnectionState.ConnectedToCrossPointAp && apNet == null && !isPhoneOnHotspotSubnet()) {
                    transitionToDisconnected(current)
                    return@launch
                }
                val reachable = probeStatusWithRetry(targetUrl, apNet, WATCHDOG_PROBE_TIMEOUT_MS)
                if (reachable) {
                    lastSuccessfulContactMs = System.currentTimeMillis()
                } else if (!isTransferInProgress() && System.currentTimeMillis() - lastSuccessfulContactMs >= UNREACHABLE_GRACE_MS) {
                    val staleMs = System.currentTimeMillis() - lastSuccessfulContactMs
                    SafeLogger.w(tag, "Device unreachable at ${SafeLogger.redactUrl(targetUrl)} (stale ${staleMs}ms); transitioning to Disconnected")
                    transitionToDisconnected(current)
                }
            } finally {
                unreachableProbeInFlight.set(false)
            }
        }
    }

    /**
     * Verifies or refreshes CrossPoint connection status when the app returns to foreground.
     */
    fun verifyConnectionOnResume() {
        val state = _connectionState.value
        if (isConnected()) {
            if (resumeProbeJob?.isActive == true) return
            resumeProbeJob = scope.launch {
                val current = _connectionState.value
                val (targetUrl, apNet) = when (current) {
                    is WifiConnectionState.ConnectedToCrossPointAp -> "http://${current.ip}" to getApNetwork()
                    is WifiConnectionState.ConnectedOnLocalNetwork -> {
                        val net = if (current.ip.contains("192.168.4.")) getApNetwork() else null
                        normalizeHttpUrl(current.ip) to net
                    }
                    else -> return@launch
                }
                if (isTransferInProgress()) {
                    startReachabilityWatchdogIfIdle()
                    return@launch
                }
                if (current is WifiConnectionState.ConnectedToCrossPointAp && apNet == null && !isPhoneOnHotspotSubnet()) {
                    transitionToDisconnected(current)
                    return@launch
                }
                val reachable = probeStatusWithRetry(targetUrl, apNet, WATCHDOG_PROBE_TIMEOUT_MS)
                if (reachable) {
                    lastSuccessfulContactMs = System.currentTimeMillis()
                    startReachabilityWatchdogIfIdle()
                } else if (!isTransferInProgress()) {
                    SafeLogger.d(tag, "On-resume probe failed for ${SafeLogger.redactUrl(targetUrl)}; transitioning to Disconnected")
                    transitionToDisconnected(current)
                }
            }
            return
        }

        if (state !is WifiConnectionState.Disconnected) return
        if (!hasLocalNetworkPermission()) return

        val now = System.currentTimeMillis()
        if (now - lastResumeDiscoveryMs < RESUME_DISCOVERY_THROTTLE_MS) return
        if (resumeProbeJob?.isActive == true) return
        lastResumeDiscoveryMs = now

        resumeProbeJob = scope.launch {
            val lanUrl = normalizeHttpUrl(getLanBaseUrl())
            val directMatch = if (!lanUrl.contains("192.168.4.1") || isPhoneOnHotspotSubnet()) {
                val probeNet = if (lanUrl.contains("192.168.4.")) getApNetwork() else null
                if (probeStatusEndpoint(lanUrl, probeNet, RESUME_LAN_PROBE_TIMEOUT_MS)) lanUrl else null
            } else {
                null
            }

            val detected = directMatch ?: autoDetectCrossPoint(preferredUrl = lanUrl)
            if (detected != null) {
                if (_connectionState.value is WifiConnectionState.Disconnected) {
                    try {
                        applyDetectedConnection(detected, CrossSendApp.instance.webDavClient)
                    } catch (e: Exception) {
                        SafeLogger.w(tag, "Failed to apply detected connection on resume", e)
                    }
                }
            }
        }
    }

    private fun normalizeHttpUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun getProbeClient(apNetwork: Network?, timeoutMs: Long): okhttp3.OkHttpClient {
        if (apNetwork == null && timeoutMs == WATCHDOG_PROBE_TIMEOUT_MS) {
            return probeBaseClient
        }
        if (apNetwork != null && timeoutMs == WATCHDOG_PROBE_TIMEOUT_MS) {
            val existing = cachedApProbeClient
            if (existing != null && apNetwork == cachedApProbeNetwork) {
                return existing
            }
            return synchronized(this) {
                val current = cachedApProbeClient
                if (current != null && apNetwork == cachedApProbeNetwork) {
                    current
                } else {
                    val built = probeBaseClient.newBuilder()
                        .socketFactory(apNetwork.socketFactory)
                        .dns(LocalDeviceHostValidator.createLocalDeviceOnlyDns(apNetwork))
                        .build()
                    cachedApProbeNetwork = apNetwork
                    cachedApProbeClient = built
                    built
                }
            }
        }
        val base = if (apNetwork != null) getProbeClient(apNetwork, WATCHDOG_PROBE_TIMEOUT_MS) else probeBaseClient
        return base.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun probeValidStatusJson(baseUrl: String, client: okhttp3.OkHttpClient): Boolean {
        return try {
            val req = okhttp3.Request.Builder()
                .url("$baseUrl/api/status")
                .header("Connection", "close")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                parseAndCacheStatusResponse(baseUrl, resp)
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun probeValidStatusJsonSuspend(baseUrl: String, client: okhttp3.OkHttpClient): Boolean =
        suspendCancellableCoroutine { cont ->
            val req = okhttp3.Request.Builder()
                .url("$baseUrl/api/status")
                .header("Connection", "close")
                .get()
                .build()
            val call = client.newCall(req)
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Exception) {}
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) {
                        cont.resumeWith(Result.success(false))
                    }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val ok = try {
                        response.use { resp -> parseAndCacheStatusResponse(baseUrl, resp) }
                    } catch (_: Exception) {
                        false
                    }
                    if (cont.isActive) {
                        cont.resumeWith(Result.success(ok))
                    }
                }
            })
        }

    private fun parseAndCacheStatusResponse(baseUrl: String, resp: okhttp3.Response): Boolean {
        if (!resp.isSuccessful) return false
        val body = resp.body?.let {
            com.crosssend.app.converter.EInkImageOptimizer.readBoundedString(it, 64L * 1024)
        } ?: return false
        if (!isValidCrossPointStatusJson(body)) return false
        try {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val status = CrossPointDeviceClient.parseStatusJson(body, cleanBase.substringAfter("://").substringBefore('/'))
            val displayName = status.rawDeviceName?.takeIf { it.isNotBlank() }
                ?: status.deviceModel?.takeIf { it.isNotBlank() }
                ?: cleanBase.substringAfter("://")
            discoveredStatusCache[cleanBase] = DiscoveredReaderCandidate(
                baseUrl = cleanBase,
                displayName = displayName,
                firmwareVersion = status.firmwareVersion,
                hardwareMac = status.hardwareMac,
                wsPort = discoveredWsPorts[cleanBase]
            )
        } catch (_: Exception) {}
        return true
    }

    private fun probeStatusEndpoint(baseUrl: String, apNetwork: Network?, timeoutMs: Long): Boolean {
        val cleanBase = normalizeHttpUrl(baseUrl)
        if (cleanBase == "http://" || cleanBase == "https://") return false
        return probeValidStatusJson(cleanBase, getProbeClient(apNetwork, timeoutMs))
    }

    private suspend fun probeStatusWithRetry(
        baseUrl: String,
        apNetwork: Network?,
        timeoutMs: Long,
        attempts: Int = 2,
        retryDelayMs: Long = 600L
    ): Boolean {
        for (attempt in 0 until attempts) {
            if (probeStatusEndpoint(baseUrl, apNetwork, timeoutMs)) {
                return true
            }
            if (attempt + 1 < attempts) {
                delay(retryDelayMs)
            }
        }
        return false
    }

    private fun isPhoneOnHotspotSubnet(): Boolean = try {
        NetworkInterface.getNetworkInterfaces()?.toList()?.any { iface ->
            iface.isUp && !iface.isLoopback && iface.inetAddresses.toList().any { addr ->
                addr is Inet4Address && addr.hostAddress?.startsWith("192.168.4.") == true
            }
        } == true
    } catch (_: Exception) {
        false
    }

    /**
     * Probes candidate IPs and uses UDP discovery (port 8134) in parallel to auto-detect CrossPoint.
     * Conforms to official crosspoint-reader discovery spec:
     * Broadcast 'hello' on UDP 8134 -> device replies 'crosspoint (on <hostname>);81'
     */
    suspend fun autoDetectCrossPoint(
        preferredUrl: String? = null,
        candidateIps: List<String> = emptyList()
    ): String? = withContext(Dispatchers.IO) {
        if (!hasLocalNetworkPermission()) {
            SafeLogger.w(tag, "Local network permission not granted on API 37+; skipping LAN discovery.")
            return@withContext null
        }

        val priorityCandidates = listOfNotNull(
            preferredUrl,
            getLanBaseUrl(),
            "http://crosspoint.local"
        )
            .distinct()
            .filter { !it.contains("192.168.4.1") }
            .toMutableList()

        val secondaryCandidates = (listOf(
            "http://picco.local",
            "http://crossink.local",
            "http://papyrix.local",
            "http://crossmux.local",
            "http://inx.local",
            "http://snapix.local",
            "http://crossplay.local",
            "http://xteink.local",
            "http://boox.local",
            "http://eegoread.local",
            "http://murphy.local",
            "http://onepage.local",
            "http://metalio.local",
            "http://m5paper.local",
            "http://reterminal.local"
        ) + candidateIps)
            .distinct()
            .filter { it !in priorityCandidates && !it.contains("192.168.4.1") }

        val hotspotGateway = resolveHotspotGatewayIp(getApNetwork() ?: resolveActiveWifiNetwork(), "192.168.4.1")
        if (isPhoneOnHotspotSubnet() || boundNetwork != null) {
            priorityCandidates.add("http://$hotspotGateway")
        }

        val detectedUrl = withTimeoutOrNull(3000L) {
            coroutineScope {
                val foundDeferred = CompletableDeferred<String>()

                val boundNet = getApNetwork()
                val apProbeClient = getProbeClient(boundNet, 1200L)
                val lanProbeClient = getProbeClient(null, 1200L)

                suspend fun probeCandidate(cand: String): String? {
                    try {
                        val isApCandidate = cand.contains("192.168.4.")
                        val probeClient = if (isApCandidate) apProbeClient else lanProbeClient
                        val finalUrl = if (cand.startsWith("http")) cand else "http://$cand"
                        val safeLocalUrl = LocalDeviceHostValidator.normalizeLocalDeviceUrl(finalUrl)
                        if (safeLocalUrl != null && probeValidStatusJsonSuspend(safeLocalUrl, probeClient)) {
                            foundDeferred.complete(safeLocalUrl)
                            return safeLocalUrl
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SecurityException) {
                        SafeLogger.w(tag, "LAN HTTP probe blocked by SecurityException for ${SafeLogger.redactUrl(cand)}", e)
                    } catch (_: Exception) {}
                    return null
                }

                val priorityJobs = priorityCandidates.distinct().map { cand ->
                    async(Dispatchers.IO) { probeCandidate(cand) }
                }

                val secondaryJobsDeferred = async(Dispatchers.IO) {
                    delay(350L)
                    if (foundDeferred.isCompleted || !isActive) return@async null
                    val secondaryJobs = secondaryCandidates.map { cand ->
                        async(Dispatchers.IO) { probeCandidate(cand) }
                    }
                    secondaryJobs.awaitAll().firstOrNull { it != null }
                }

                val nsdJob = async(Dispatchers.IO) {
                    try {
                        discoverViaNsd(lanProbeClient)?.also { resolved ->
                            foundDeferred.complete(resolved)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }

                val udpJob = async(Dispatchers.IO) {
                    var multicastLock: WifiManager.MulticastLock? = null
                    try {
                        multicastLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                            ?.createMulticastLock("crosssend_udp")
                            ?.apply {
                                setReferenceCounted(false)
                                acquire()
                            }

                        DatagramSocket().use { socket ->
                            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                                if (cause != null) {
                                    try {
                                        socket.close()
                                    } catch (_: Exception) {}
                                }
                            }
                            try {
                                socket.broadcast = true
                            val data = "hello".toByteArray(Charsets.UTF_8)

                            val broadcastTargets = mutableSetOf<InetAddress>()
                            try {
                                broadcastTargets.add(InetAddress.getByName("255.255.255.255"))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {}

                            try {
                                val subnets = NetworkInterface.getNetworkInterfaces()?.toList()
                                    ?.flatMap { it.interfaceAddresses }
                                    ?.mapNotNull { it.broadcast }
                                if (subnets != null) {
                                    broadcastTargets.addAll(subnets)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {}

                            for (target in broadcastTargets) {
                                try {
                                    val packet = DatagramPacket(data, data.size, target, 8134)
                                    socket.send(packet)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {}
                            }

                            val deadlineMs = System.currentTimeMillis() + 1400L
                            val buf = ByteArray(256)
                            while (isActive) {
                                val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt()
                                if (remainingMs <= 0) break
                                socket.soTimeout = remainingMs
                                val recvPacket = DatagramPacket(buf, buf.size)
                                try {
                                    socket.receive(recvPacket)
                                } catch (_: java.net.SocketTimeoutException) {
                                    break
                                }
                                val packetAddress = recvPacket.address
                                if (packetAddress == null || !LocalDeviceHostValidator.isAllowedLocalAddress(packetAddress)) {
                                    SafeLogger.w(tag, "Ignored UDP discovery reply from non-local source address")
                                    continue
                                }

                                val reply = String(recvPacket.data, 0, recvPacket.length, Charsets.UTF_8).trim()
                                val replyLower = reply.lowercase(Locale.ROOT)
                                val isKnownDevice = listOf(
                                    "crosspoint", "crossplay", "crossink", "crossmux", "papyrix", "snapix", "inx",
                                    "xteink", "picco", "pico", "boox", "eegoread", "m5paper", "reterminal", "murphy",
                                    "metalio", "onepage"
                                ).any { replyLower.startsWith(it) }
                                if (isKnownDevice) {
                                    val portPart = if (reply.contains(';')) reply.substringAfterLast(';').trim() else ""
                                    val validPort = portPart.toIntOrNull()?.takeIf { it in 1..65535 }
                                    val rawHost = packetAddress.hostAddress?.substringBefore('%').orEmpty()
                                    val formattedHost = if (rawHost.contains(':')) "[$rawHost]" else rawHost
                                    val port80Url = LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://$formattedHost")
                                    if (port80Url != null) {
                                        var verifiedUrl: String? = null
                                        if (probeValidStatusJsonSuspend(port80Url, lanProbeClient)) {
                                            verifiedUrl = port80Url
                                        } else if (validPort != null && validPort != 80 && validPort != 81) {
                                            val candidateUrl = LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://$formattedHost:$validPort")
                                            if (candidateUrl != null && probeValidStatusJsonSuspend(candidateUrl, lanProbeClient)) {
                                                verifiedUrl = candidateUrl
                                            }
                                        }

                                        if (verifiedUrl != null) {
                                            if (validPort != null) {
                                                val cleanVerified = verifiedUrl.trim().trimEnd('/')
                                                discoveredWsPorts[cleanVerified] = validPort
                                                discoveredStatusCache[cleanVerified]?.let { existing ->
                                                    discoveredStatusCache[cleanVerified] = existing.copy(wsPort = validPort)
                                                }
                                            }
                                            foundDeferred.complete(verifiedUrl)
                                            return@async verifiedUrl
                                        }
                                    }
                                }
                            }
                            } finally {
                                cancelHandle?.dispose()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SecurityException) {
                        SafeLogger.w(tag, "UDP discovery blocked by SecurityException", e)
                    } catch (_: Exception) {
                    } finally {
                        try {
                            if (multicastLock?.isHeld == true) {
                                multicastLock.release()
                            }
                        } catch (_: Exception) {}
                    }
                    null
                }

                val allDeferreds = priorityJobs + listOf(secondaryJobsDeferred, udpJob, nsdJob)

                select<String?> {
                    foundDeferred.onAwait { found ->
                        allDeferreds.forEach { it.cancel() }
                        found
                    }
                    async {
                        val results = allDeferreds.awaitAll()
                        results.firstOrNull { it != null }
                    }.onAwait { it }
                }
            }
        }

        if (detectedUrl != null) {
            SafeLogger.d(tag, "Auto-detected reader at ${SafeLogger.redactUrl(detectedUrl)}")
        }

        detectedUrl
    }

    private fun probeAndCompleteNsdHost(
        hostAddr: InetAddress?,
        port: Int,
        probeClient: okhttp3.OkHttpClient,
        resultDeferred: CompletableDeferred<String?>
    ): Boolean {
        val rawHost = hostAddr?.hostAddress?.substringBefore('%') ?: return false
        if (!LocalDeviceHostValidator.isAllowedLocalAddress(hostAddr)) return false
        val formattedHost = if (rawHost.contains(':')) "[$rawHost]" else rawHost
        val portSuffix = if (port in 1..65535 && port != 80) ":$port" else ""
        val candidateUrl = LocalDeviceHostValidator.normalizeLocalDeviceUrl("http://$formattedHost$portSuffix")
        if (candidateUrl != null && probeValidStatusJson(candidateUrl, probeClient)) {
            resultDeferred.complete(candidateUrl)
            return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverViaNsd(probeClient: okhttp3.OkHttpClient): String? {
        val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return null
        val knownPrefixes = listOf(
            "crosspoint", "crossplay", "crossink", "crossmux", "papyrix", "snapix", "inx",
            "xteink", "picco", "pico", "boox", "eegoread", "murphy",
            "m5paper", "reterminal", "metalio", "onepage"
        )
        val resultDeferred = CompletableDeferred<String?>()
        val resolvingServices = ConcurrentHashMap.newKeySet<String>()
        val resolveMutex = Mutex()
        val activeInfoCallbacks = java.util.concurrent.CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()
        var discoveryListener: NsdManager.DiscoveryListener? = null

        return try {
            withTimeoutOrNull(2500L) {
                coroutineScope {
                    val nsdScope = this
                    val listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(serviceType: String) {}
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                            resultDeferred.complete(null)
                        }
                        override fun onDiscoveryStopped(serviceType: String) {}
                        override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

                        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                            val serviceName = serviceInfo.serviceName
                            val lowerName = serviceName.lowercase(Locale.ROOT)
                            if (knownPrefixes.none { lowerName.contains(it) }) return
                            if (!resolvingServices.add(serviceName)) return

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                try {
                                    val infoCallback = object : NsdManager.ServiceInfoCallback {
                                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                                            resolvingServices.remove(serviceName)
                                        }

                                        override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                                            val addresses = updatedInfo.hostAddresses
                                            val port = updatedInfo.port
                                            nsdScope.launch(Dispatchers.IO) {
                                                try {
                                                    for (hostAddr in addresses) {
                                                        if (probeAndCompleteNsdHost(hostAddr, port, probeClient, resultDeferred)) {
                                                            break
                                                        }
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (_: Exception) {
                                                } finally {
                                                    resolvingServices.remove(serviceName)
                                                }
                                            }
                                        }

                                        override fun onServiceLost() {}
                                        override fun onServiceInfoCallbackUnregistered() {}
                                    }
                                    activeInfoCallbacks.add(infoCallback)
                                    nsdManager.registerServiceInfoCallback(
                                        serviceInfo,
                                        java.util.concurrent.Executor { it.run() },
                                        infoCallback
                                    )
                                } catch (_: Exception) {
                                    resolvingServices.remove(serviceName)
                                }
                            } else {
                                nsdScope.launch(Dispatchers.IO) {
                                    resolveMutex.withLock {
                                        try {
                                            val resolvedDeferred = CompletableDeferred<NsdServiceInfo?>()
                                            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                                    resolvedDeferred.complete(null)
                                                }

                                                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                                    resolvedDeferred.complete(resolvedInfo)
                                                }
                                            })
                                            val resolvedInfo = resolvedDeferred.await()
                                            if (resolvedInfo != null) {
                                                probeAndCompleteNsdHost(
                                                    resolvedInfo.host,
                                                    resolvedInfo.port,
                                                    probeClient,
                                                    resultDeferred
                                                )
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                        } finally {
                                            resolvingServices.remove(serviceName)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    discoveryListener = listener
                    nsdManager.discoverServices("_http._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                    resultDeferred.await()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                for (cb in activeInfoCallbacks) {
                    try {
                        nsdManager.unregisterServiceInfoCallback(cb)
                    } catch (_: Exception) {}
                }
            }
            discoveryListener?.let { listener ->
                try {
                    nsdManager.stopServiceDiscovery(listener)
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun connectOrDiscover(webDavClient: WebDavClient): Boolean {
        if (_connectionState.value is WifiConnectionState.ConnectingToAp ||
            _connectionState.value is WifiConnectionState.SearchingOnLan
        ) {
            cancelConnectionAttempt()
            return false
        }

        if (!hasLocalNetworkPermission()) {
            SafeLogger.w(tag, "Local network permission not granted on API 37+; aborting connectOrDiscover.")
            _connectionState.value = WifiConnectionState.Error(
                context.getString(com.crosssend.app.R.string.wifi_error_local_network_permission)
            )
            return false
        }

        _connectionState.value = WifiConnectionState.SearchingOnLan

        return coroutineScope {
            val currentJob = coroutineContext[Job]
            discoveryJob = currentJob
            try {
                // 1. Try discovering CrossPoint on the local Wi-Fi network (LAN) first
                val detected = autoDetectCrossPoint(preferredUrl = getLanBaseUrl())
                if (!isActive) return@coroutineScope false
                if (detected != null) {
                    val connected = applyDetectedConnection(detected, webDavClient)
                    if (!connected) {
                        _connectionState.value = WifiConnectionState.Disconnected
                    }
                    return@coroutineScope connected
                }

                // 2. If not reachable on LAN, connect to the CrossPoint Hotspot AP
                if (!isActive) return@coroutineScope false
                connectToCrossPointAp()
                false
            } finally {
                if (discoveryJob === currentJob) {
                    discoveryJob = null
                }
            }
        }
    }

    fun isConnected(): Boolean {
        return _connectionState.value is WifiConnectionState.ConnectedToCrossPointAp ||
                _connectionState.value is WifiConnectionState.ConnectedOnLocalNetwork
    }

    companion object {
        private const val PREF_TRUSTED_LAN_IDENTITIES = "trusted_lan_reader_identities"
        private const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        private const val WATCHDOG_PROBE_TIMEOUT_MS = 5_000L
        private const val WATCHDOG_MAX_FAILURES = 3
        private const val UNREACHABLE_GRACE_MS = 10_000L
        private const val RESUME_LAN_PROBE_TIMEOUT_MS = 1_500L
        private const val RESUME_DISCOVERY_THROTTLE_MS = 5_000L

        internal fun isValidCrossPointStatusJson(jsonStr: String): Boolean {
            val trimmed = jsonStr.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
            return try {
                val obj = JSONObject(trimmed)
                val hasFirmwareKey = obj.has("version") ||
                    obj.has("firmware") ||
                    obj.has("firmwareFamily") ||
                    obj.has("family") ||
                    obj.has("fork")
                val hasDeviceKey = obj.has("mode") ||
                    obj.has("wifi_mode") ||
                    obj.has("freeHeap") ||
                    obj.has("free_heap") ||
                    obj.has("device") ||
                    obj.has("board") ||
                    obj.has("model") ||
                    obj.has("uptime") ||
                    obj.has("ip") ||
                    obj.has("hardwareMac")
                hasFirmwareKey && hasDeviceKey
            } catch (_: Exception) {
                false
            }
        }
    }
}
