package dev.wifilite

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

enum class Requirement { PRECISE_LOCATION, NEARBY_DEVICES, LOCATION_SERVICE, WIFI, INTERNET }

data class SystemReadiness(
    val preciseLocation: Boolean = false,
    val nearbyDevices: Boolean = false,
    val locationEnabled: Boolean = false,
    val wifiEnabled: Boolean = false,
    val internetAvailable: Boolean = false
) {
    fun missingForScan(randomLocation: Boolean = false): List<Requirement> = buildList {
        // 随机坐标模式不消费真实定位，不强制定位权限/开关；系统硬性限制改为扫描后提示
        if (!randomLocation) {
            if (!preciseLocation) add(Requirement.PRECISE_LOCATION)
            if (!locationEnabled) add(Requirement.LOCATION_SERVICE)
        }
        if (!nearbyDevices) add(Requirement.NEARBY_DEVICES)
        if (!wifiEnabled) add(Requirement.WIFI)
        if (!internetAvailable) add(Requirement.INTERNET)
    }

    fun missingForInternet(): List<Requirement> =
        if (internetAvailable) emptyList() else listOf(Requirement.INTERNET)

    fun missingForConnection(randomLocation: Boolean = false): List<Requirement> = buildList {
        if (!randomLocation) {
            if (!preciseLocation) add(Requirement.PRECISE_LOCATION)
            if (!locationEnabled) add(Requirement.LOCATION_SERVICE)
        }
        if (!nearbyDevices) add(Requirement.NEARBY_DEVICES)
        if (!wifiEnabled) add(Requirement.WIFI)
    }

    companion object {
        fun read(context: Context): SystemReadiness {
            fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            return SystemReadiness(
                granted(Manifest.permission.ACCESS_FINE_LOCATION),
                Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.NEARBY_WIFI_DEVICES),
                context.getSystemService(LocationManager::class.java).isLocationEnabled,
                context.applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled,
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            )
        }
    }
}
