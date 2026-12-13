package dev.wifilite

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dev.wifilite.presentation.WifiAction
import dev.wifilite.presentation.WifiViewModel
import dev.wifilite.ui.WifiApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class MainActivity : ComponentActivity() {
    private val model: WifiViewModel by viewModels()
    private val permissionHistory by lazy {
        getSharedPreferences("permission-requests", MODE_PRIVATE)
    }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var receiverRegistered = false
    private var networkRegistered = false
    private var pendingExportContent: String? = null

    private fun refreshSystemState() {
        model.systemChanged(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    private val systemChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = refreshSystemState()
    }

    private val networkChanges = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread(::refreshSystemState)
        override fun onLost(network: Network) = runOnUiThread(::refreshSystemState)
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            runOnUiThread(::refreshSystemState)
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshSystemState() }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        refreshSystemState()
        if (results.values.any { granted -> !granted }) {
            model.showSnackbar("权限尚未开启，请允许后继续")
        }
    }

    private val createSnapshotDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val content = pendingExportContent
        pendingExportContent = null
        if (uri != null && content != null) {
            lifecycleScope.launch {
                runCatching { writeSnapshotDocument(uri, content) }
                    .onSuccess { model.showSnackbar("快照 JSON 已导出") }
                    .onFailure { model.showSnackbar("导出失败：${it.message ?: "无法写入文件"}") }
            }
        }
    }

    private val openSnapshotDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                runCatching { readSnapshotDocument(uri) }
                    .onSuccess { model.onAction(WifiAction.ImportSnapshotJson(it)) }
                    .onFailure { model.showSnackbar("导入失败：${it.message ?: "无法读取文件"}") }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false //小米设备导航栏修复
        }
        setContent {
            WifiTheme {
                val state by model.state.collectAsStateWithLifecycle()
                WifiApp(
                    state = state,
                    effects = model.effects,
                    onAction = model::onAction,
                    onRequirement = ::resolveRequirement,
                    onOpenUrl = ::openExternalUrl,
                    onExitApplication = ::finishAffinity,
                    onCreateJsonDocument = ::createJsonDocument,
                    onOpenJsonDocument = ::openJsonDocument
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(
            this, systemChanges, filter, ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
        runCatching { connectivity.registerDefaultNetworkCallback(networkChanges) }
            .onSuccess { networkRegistered = true }
    }

    override fun onResume() {
        super.onResume()
        model.systemChanged(true)
    }

    override fun onPause() {
        model.systemChanged(false)
        super.onPause()
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(systemChanges)
            receiverRegistered = false
        }
        if (networkRegistered) {
            connectivity.unregisterNetworkCallback(networkChanges)
            networkRegistered = false
        }
        super.onStop()
    }

    private fun resolveRequirement(requirement: Requirement) {
        when (requirement) {
            Requirement.PRECISE_LOCATION,
            Requirement.NEARBY_DEVICES -> requestPermissions(requirement)
            Requirement.LOCATION_SERVICE -> openSettings(
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            )
            Requirement.WIFI -> openSettings(Intent(
                if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI
                else Settings.ACTION_WIFI_SETTINGS
            ))
            Requirement.INTERNET -> openSettings(Intent(
                if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                else Settings.ACTION_WIRELESS_SETTINGS
            ))
        }
    }

    private fun requestPermissions(requirement: Requirement) {
        val permissions = when {
            requirement == Requirement.PRECISE_LOCATION -> arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else -> return
        }
        val permanentlyDenied = permissions.any { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED &&
                permissionHistory.getBoolean(permission, false) &&
                !shouldShowRequestPermissionRationale(permission)
        }
        if (permanentlyDenied) {
            openSettings(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            ))
        } else {
            permissionHistory.edit().apply {
                permissions.forEach { putBoolean(it, true) }
            }.apply()
            permissionsLauncher.launch(permissions)
        }
    }

    private fun openSettings(intent: Intent) {
        runCatching { settingsLauncher.launch(intent) }
            .onFailure {
                runCatching { settingsLauncher.launch(Intent(Settings.ACTION_SETTINGS)) }
                    .onFailure { model.showSnackbar("无法打开系统设置") }
            }
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            model.showSnackbar("无法打开浏览器")
        }
    }

    private fun createJsonDocument(suggestedName: String, content: String) {
        pendingExportContent = content
        runCatching { createSnapshotDocument.launch(suggestedName) }.onFailure {
            pendingExportContent = null
            model.showSnackbar("无法打开文件保存界面")
        }
    }

    private fun openJsonDocument() {
        runCatching {
            openSnapshotDocument.launch(arrayOf("application/json", "text/json", "text/plain"))
        }.onFailure {
            model.showSnackbar("无法打开文件选择界面")
        }
    }

    private suspend fun writeSnapshotDocument(uri: Uri, content: String) = withContext(Dispatchers.IO) {
        val stream = contentResolver.openOutputStream(uri, "wt")
            ?: error("无法打开所选文件")
        stream.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
    }

    private suspend fun readSnapshotDocument(uri: Uri): String = withContext(Dispatchers.IO) {
        val stream = contentResolver.openInputStream(uri) ?: error("无法打开所选文件")
        stream.use { input ->
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MaxImportBytes) { "JSON 文件超过 8 MiB" }
                result.write(buffer, 0, count)
            }
            result.toByteArray().toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }
    }

    private companion object {
        const val MaxImportBytes = 8 * 1024 * 1024
    }
}

@Composable
private fun WifiTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
        dark -> darkColorScheme(primary = Color(0xFF8CD4C1))
        else -> lightColorScheme(
            primary = Color(0xFF006B58),
            secondary = Color(0xFF4D635C)
        )
    }
    MaterialTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.expressive(),
        content = content
    )
}
