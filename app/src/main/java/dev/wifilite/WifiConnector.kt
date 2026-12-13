package dev.wifilite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

sealed interface ConnectionEvent {
    data object Available : ConnectionEvent
    data object Unavailable : ConnectionEvent
    data object Lost : ConnectionEvent
}

class WifiConnector(context: Context) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var legacyState: LegacyState? = null

    fun request(network: WifiNetwork, password: String, onEvent: (ConnectionEvent) -> Unit) {
        if (network.capabilities.contains("WEP", true)) {
            error("系统连接接口不支持 WEP 网络")
        }
        release()
        if (Build.VERSION.SDK_INT >= 29) requestSpecifier(network, password, onEvent)
        else requestLegacy(network, password, onEvent)
    }

    fun release() {
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
        legacyState?.let { state ->
            mainHandler.removeCallbacks(state.timeout)
            runCatching { appContext.unregisterReceiver(state.receiver) }
        }
        legacyState = null
    }

    @RequiresApi(29)
    private fun requestSpecifier(network: WifiNetwork, password: String, onEvent: (ConnectionEvent) -> Unit) {
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(network.ssid)
            .setBssid(MacAddress.fromString(network.bssid))
            .apply {
                if (network.capabilities.contains("SAE", true) &&
                    !network.capabilities.contains("PSK", true)) setWpa3Passphrase(password)
                else setWpa2Passphrase(password)
            }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .setNetworkSpecifier(specifier)
            .build()
        val created = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(available: Network) {
                if (callback === this) onEvent(ConnectionEvent.Available)
            }
            override fun onUnavailable() {
                if (callback === this) {
                    callback = null
                    onEvent(ConnectionEvent.Unavailable)
                }
            }
            override fun onLost(lost: Network) {
                if (callback === this) onEvent(ConnectionEvent.Lost)
            }
        }
        callback = created
        try {
            connectivity.requestNetwork(request, created, ConnectTimeoutMs.toInt())
        } catch (error: Exception) {
            callback = null
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun requestLegacy(network: WifiNetwork, password: String, onEvent: (ConnectionEvent) -> Unit) {
        val configuration = WifiConfiguration().apply {
            SSID = "\"${network.ssid}\""
            preSharedKey = "\"${password}\""
            // Android 9 没有 WPA3 连接入口，SAE 网络也以 PSK 凭据尝试
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        }
        val networkId = wifiManager.addNetwork(configuration)
        check(networkId != -1) { "系统拒绝添加 Wi-Fi 网络配置" }
        LegacyState(network, networkId, onEvent).apply {
            legacyState = this
            start()
        }
    }

    @Suppress("DEPRECATION")
    private inner class LegacyState(
        val network: WifiNetwork,
        val networkId: Int,
        val onEvent: (ConnectionEvent) -> Unit,
    ) {
        private var connected = false
        private var finished = false
        val timeout = Runnable { finish(ConnectionEvent.Unavailable, removeConfig = true) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiManager.SUPPLICANT_STATE_CHANGED_ACTION ->
                        if (intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1) ==
                            WifiManager.ERROR_AUTHENTICATING
                        ) finish(ConnectionEvent.Unavailable, removeConfig = true)
                    WifiManager.NETWORK_STATE_CHANGED_ACTION -> if (!connected) {
                        val info = wifiManager.connectionInfo
                        if (info.bssid.equals(network.bssid, true) &&
                            info.supplicantState == SupplicantState.COMPLETED
                        ) {
                            connected = true
                            mainHandler.removeCallbacks(timeout)
                            onEvent(ConnectionEvent.Available)
                        }
                    } else {
                        val info = IntentCompat.getParcelableExtra(
                            intent, WifiManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java
                        )
                        if (info?.detailedState == NetworkInfo.DetailedState.DISCONNECTED) {
                            finish(ConnectionEvent.Lost, removeConfig = false)
                        }
                    }
                }
            }
        }

        fun start() {
            ContextCompat.registerReceiver(
                appContext, receiver,
                IntentFilter().apply {
                    addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                    addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)
                },
                ContextCompat.RECEIVER_EXPORTED
            )
            if (!wifiManager.enableNetwork(networkId, true)) {
                finish(ConnectionEvent.Unavailable, removeConfig = true)
                return
            }
            wifiManager.reconnect()
            mainHandler.postDelayed(timeout, ConnectTimeoutMs)
        }

        fun finish(event: ConnectionEvent, removeConfig: Boolean) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacks(timeout)
            runCatching { appContext.unregisterReceiver(receiver) }
            if (removeConfig) runCatching { wifiManager.removeNetwork(networkId) }
            if (legacyState === this) legacyState = null
            onEvent(event)
        }
    }

    private companion object { const val ConnectTimeoutMs = 60_000L }
}
