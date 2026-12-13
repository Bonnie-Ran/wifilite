package dev.wifilite

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class WifiScanner(private val context: Context) {
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private val locationManager = context.getSystemService(LocationManager::class.java)

    @SuppressLint("MissingPermission")
    suspend fun scan(randomLocation: Boolean = false): List<WifiNetwork> {
        check(wifiManager.isWifiEnabled) { "请开启 Wi-Fi 后继续" }
        if (!randomLocation) {
            check(locationManager.isLocationEnabled) { "请开启定位服务后继续" }
        }
        val results = try {
            withTimeout(30_000) { awaitScanResults() }
        } catch (timeout: TimeoutCancellationException) {
            error("扫描超时：系统 30 秒内未返回 Wi-Fi 列表，请稍后重试")
        } catch (security: SecurityException) {
            error("未扫到网络：Android 12 及以下系统要求 Wi-Fi 扫描必须授予位置权限（随机坐标仅替换上传坐标），请授权后重试")
        }
        if (results.isEmpty() && randomLocation && Build.VERSION.SDK_INT < 33) {
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.ACCESS_FINE_LOCATION
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                error("未扫到网络：Android 12 及以下系统要求 Wi-Fi 扫描必须授予位置权限（随机坐标仅替换上传坐标），请授权后重试")
            }
            if (!locationManager.isLocationEnabled) {
                error("未扫到网络：Android 12 及以下系统在定位开关关闭时不返回 Wi-Fi 扫描结果（随机坐标仅替换上传坐标），请开启系统定位后重试")
            }
        }
        return results
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitScanResults(): List<WifiNetwork> = suspendCancellableCoroutine { continuation ->
            var registered = false
            lateinit var receiver: BroadcastReceiver
            fun unregister() {
                if (registered) {
                    registered = false
                    runCatching { context.unregisterReceiver(receiver) }
                }
            }
            receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    if (intent?.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION || !continuation.isActive) return
                    unregister()
                    if (!intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) {
                        continuation.resumeWithException(IllegalStateException("系统未更新扫描结果，可能达到扫描频率限制，请稍后重试"))
                        return
                    }
                    try {
                        val results = wifiManager.scanResults
                            .filter { it.SSID.isNotBlank() && it.BSSID.isNotBlank() }
                            .groupBy { it.BSSID.lowercase() }
                            .mapNotNull { (_, entries) -> entries.maxByOrNull { it.level } }
                            .sortedByDescending { it.level }
                            .map { WifiNetwork(it.SSID, it.BSSID.lowercase(), it.capabilities, it.level, it.frequency, it.timestamp) }
                        Log.d(TAG, "scan broadcast updated=true count=${results.size}")
                        continuation.resume(results)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            }
            try {
                ContextCompat.registerReceiver(context, receiver,
                    IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_EXPORTED)
                registered = true
                continuation.invokeOnCancellation { unregister() }
                val accepted = wifiManager.startScan()
                Log.d(TAG, "startScan accepted=$accepted; waiting for broadcast")
                if (!accepted && continuation.isActive) {
                    unregister()
                    continuation.resumeWithException(IllegalStateException("系统拒绝发起新的 Wi-Fi 扫描，请稍后重试"))
                }
            } catch (error: Exception) {
                unregister()
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    @SuppressLint("MissingPermission")
    suspend fun currentLocation(): GeoPoint {
        check(locationManager.isLocationEnabled) { "请开启系统定位服务后继续" }
        val providers = listOf(
            "fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER
        ).filter { name ->
            runCatching {
                locationManager.getProvider(name) != null && locationManager.isProviderEnabled(name)
            }.getOrDefault(false)
        }
        check(providers.isNotEmpty()) { "没有可用的定位服务，请将系统定位模式设为“高精确度”后重试" }
        cachedWithin(providers, FreshLocationMs)?.let { return asPoint(it, "recent-cache") }
        // 同时监听全部可用 provider，新鲜结果先到先用；
        // requestSingleUpdate 在部分国产 ROM（如 MIUI）上不回调，不能用
        firstFixWithin(providers)?.let { return asPoint(it, "current") }
        // 老设备现场定位常失败，放宽到 10 分钟内的历史定位兜底，仍远比设置里的随机坐标精确
        cachedWithin(providers, RelaxedLocationMs)?.let { return asPoint(it, "stale-cache") }
        error("暂时无法取得定位：请确认系统定位模式为“高精确度”、应用的位置权限（含网络定位）已允许，或到窗边重试；也可在设置中改用随机坐标查询")
    }

    private fun cachedWithin(providers: List<String>, maxAgeMs: Long): Location? =
        providers.mapNotNull { runCatching { locationManager.getLastKnownLocation(it) }.getOrNull() }
            .filter { isRecent(it, maxAgeMs) }
            .maxByOrNull { it.elapsedRealtimeNanos }

    private fun isRecent(location: Location, maxAgeMs: Long = FreshLocationMs): Boolean {
        val age = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L
        return age in 0..maxAgeMs
    }

    private fun asPoint(location: Location, source: String): GeoPoint {
        Log.d(TAG, "location available source=$source provider=${location.provider} accuracy=${location.accuracy}")
        return GeoPoint(location.longitude, location.latitude, if (location.hasAltitude()) location.altitude else 0.0)
    }

    @SuppressLint("MissingPermission")
    private suspend fun firstFixWithin(providers: List<String>): Location? =
        withTimeoutOrNull(LiveLocationTimeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val listener = LocationListener { location ->
                    if (isRecent(location) && continuation.isActive) continuation.resume(location)
                }
                providers.forEach { provider ->
                    runCatching {
                        locationManager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                    }
                }
                continuation.invokeOnCancellation {
                    runCatching { locationManager.removeUpdates(listener) }
                }
            }
        }

    private companion object {
        const val TAG = "WifiLite"
        const val FreshLocationMs = 120_000L
        const val RelaxedLocationMs = 600_000L
        const val LiveLocationTimeoutMs = 20_000L
    }
}
