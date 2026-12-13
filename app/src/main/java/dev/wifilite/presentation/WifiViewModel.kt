package dev.wifilite.presentation

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.wifilite.ConnectionEvent
import dev.wifilite.AppSettingsStore
import dev.wifilite.EnvironmentSnapshot
import dev.wifilite.IdentityStore
import dev.wifilite.ProtocolClient
import dev.wifilite.Requirement
import dev.wifilite.SnapshotStore
import dev.wifilite.SystemReadiness
import dev.wifilite.WifiConnector
import dev.wifilite.WifiScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.security.SecureRandom

private sealed interface PendingAction {
    data class LiveScan(val previous: EnvironmentResult?) : PendingAction
    data class LiveRefresh(val result: EnvironmentResult) : PendingAction
    data class SnapshotQuery(val snapshotId: String, val previous: EnvironmentResult?) : PendingAction
    data class FetchPasswords(val request: NetworkRequestContext) : PendingAction
    data class Connect(val selection: PasswordSelection) : PendingAction
}

class WifiViewModel(application: Application) : AndroidViewModel(application) {
    private val identities = IdentityStore(application)
    private val protocol = ProtocolClient(application, identities)
    private val scanner = WifiScanner(application)
    private val connector = WifiConnector(application)
    private val storage = SnapshotStore(application)
    private val settings = AppSettingsStore(application)
    private val locationRandom = SecureRandom()
    private var readiness = SystemReadiness.read(application)

    private val mutableState = MutableStateFlow(
        AppUiState(
            identity = identities.getOrCreate(),
            useRandomBeijingLocation = settings.useRandomBeijingLocation,
            termsAccepted = settings.termsAccepted
        )
    )
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<WifiEffect>(extraBufferCapacity = 8)
    val effects = mutableEffects.asSharedFlow()

    private var foreground = false
    private var pending: PendingAction? = null
    private var running: PendingAction? = null
    private var resolvingScanRequirement: Requirement? = null
    private var operation: Job? = null
    private var storageJob: Job? = null

    init { loadSnapshots() }

    fun systemChanged(resumed: Boolean) {
        foreground = resumed
        readiness = SystemReadiness.read(getApplication())
        if (pending is PendingAction.LiveScan &&
            resolvingScanRequirement !in readiness.missingForScan(
                mutableState.value.useRandomBeijingLocation
            )
        ) {
            resolvingScanRequirement = null
        }
        if (pending != null) continuePending()
    }

    fun showSnackbar(message: String) {
        mutableEffects.tryEmit(WifiEffect.ShowSnackbar(message))
    }

    fun onAction(action: WifiAction) {
        when (action) {
            is WifiAction.Navigate -> mutableState.update {
                it.copy(destination = action.destination, overlay = null)
            }
            WifiAction.Scan -> startLiveScan()
            WifiAction.RefreshLiveStatus -> currentLiveResult()?.let {
                enqueue(PendingAction.LiveRefresh(it))
            }
            WifiAction.CancelOperation -> cancelOperation()
            is WifiAction.ResolveRequirement -> mutableEffects.tryEmit(
                WifiEffect.ResolveRequirement(action.requirement)
            )
            is WifiAction.SetLiveFilter -> updateLiveFilter(action.filter)
            is WifiAction.SetSnapshotFilter -> updateSnapshotFilter(action.filter)
            WifiAction.ReloadSnapshots -> loadSnapshots()
            is WifiAction.OpenSnapshot -> openSnapshot(action.id)
            WifiAction.CloseSnapshot -> closeSnapshot()
            WifiAction.QueryOpenSnapshot -> queryOpenSnapshot()
            is WifiAction.FetchPasswords -> fetchPasswords(action.source, action.bssid)
            is WifiAction.SelectPassword -> selectPassword(action.index)
            WifiAction.ConnectSelectedPassword -> connectSelectedPassword()
            WifiAction.RetryPasswordFetch -> retryPasswordFetch()
            WifiAction.ReturnToPasswordSelection -> returnToPasswordSelection()
            WifiAction.DismissConnection -> dismissConnection()
            WifiAction.OpenIdentityEditor -> mutableState.update {
                it.copy(overlay = OverlayState.EditIdentity(it.identity))
            }
            is WifiAction.ChangeIdentityDraft -> mutableState.update { current ->
                val editor = current.overlay as? OverlayState.EditIdentity ?: return@update current
                current.copy(overlay = editor.copy(value = action.value))
            }
            WifiAction.RandomizeIdentityDraft -> mutableState.update { current ->
                val editor = current.overlay as? OverlayState.EditIdentity ?: return@update current
                current.copy(overlay = editor.copy(value = identities.randomValue()))
            }
            WifiAction.ConfirmIdentityChange -> applyIdentity()
            is WifiAction.SetRandomBeijingLocation -> {
                settings.setUseRandomBeijingLocation(action.enabled)
                mutableState.update { it.copy(useRandomBeijingLocation = action.enabled) }
            }
            WifiAction.AcceptTerms -> {
                settings.setTermsAccepted(true)
                mutableState.update { it.copy(termsAccepted = true) }
            }
            WifiAction.DeclineTerms -> mutableEffects.tryEmit(WifiEffect.ExitApplication)
            is WifiAction.OpenExternalUrl -> mutableEffects.tryEmit(WifiEffect.OpenUrl(action.url))
            WifiAction.OpenSaveSnapshot -> openSaveSnapshot()
            is WifiAction.ChangeSnapshotName -> mutableState.update { current ->
                val overlay = current.overlay as? OverlayState.SaveSnapshot ?: return@update current
                current.copy(overlay = overlay.copy(name = action.value.take(80)))
            }
            WifiAction.ConfirmSaveSnapshot -> saveSnapshot()
            is WifiAction.RequestSnapshotDelete -> requestSnapshotDelete(action.id)
            WifiAction.ConfirmSnapshotDelete -> deleteSnapshot()
            is WifiAction.RequestSnapshotRename -> requestSnapshotRename(action.id)
            is WifiAction.ChangeSnapshotNameDraft -> mutableState.update { current ->
                val rename = current.overlay as? OverlayState.RenameSnapshot ?: return@update current
                current.copy(overlay = rename.copy(value = action.value.take(80)))
            }
            WifiAction.ConfirmSnapshotRename -> renameSnapshot()
            is WifiAction.ExportSnapshot -> exportSnapshot(action.id)
            WifiAction.RequestSnapshotImport -> mutableEffects.tryEmit(WifiEffect.OpenJsonDocument)
            is WifiAction.ImportSnapshotJson -> importSnapshots(action.content)
            is WifiAction.ShowEnvironmentDetails -> mutableState.update {
                it.copy(overlay = OverlayState.EnvironmentDetails(action.title, action.environment))
            }
            WifiAction.DismissOverlay -> mutableState.update { it.copy(overlay = null) }
        }
    }

    private fun enqueue(action: PendingAction) {
        if (operation?.isActive == true) {
            showSnackbar("当前操作完成后再试")
            return
        }
        pending = action
        if (action is PendingAction.LiveScan) resolvingScanRequirement = null
        readiness = SystemReadiness.read(getApplication())
        continuePending()
    }

    private fun startLiveScan() {
        if (operation?.isActive == true) {
            showSnackbar("当前操作完成后再试")
            return
        }
        if (pending is PendingAction.LiveScan) {
            resolvingScanRequirement = null
            continuePending()
        } else {
            enqueue(PendingAction.LiveScan(currentLiveResult()))
        }
    }

    private fun continuePending() {
        val action = pending ?: return
        val missing = requirementsFor(action)
        if (missing.isNotEmpty()) {
            if (action is PendingAction.LiveScan) {
                if (foreground && resolvingScanRequirement == null) {
                    resolvingScanRequirement = missing.first()
                    mutableEffects.tryEmit(WifiEffect.ResolveRequirement(missing.first()))
                }
            } else {
                renderBlocked(action, missing)
            }
            return
        }
        if (!foreground) return
        resolvingScanRequirement = null
        pending = null
        running = action
        operation = viewModelScope.launch {
            try {
                when (action) {
                    is PendingAction.LiveScan -> scanLive(action)
                    is PendingAction.LiveRefresh -> refreshLive(action)
                    is PendingAction.SnapshotQuery -> querySnapshot(action)
                    is PendingAction.FetchPasswords -> fetchPasswordCandidates(action)
                    is PendingAction.Connect -> connect(action)
                }
            } catch (timeout: TimeoutCancellationException) {
                handleFailure(action, "操作超时，请稍后重试")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Operation failed (${error.javaClass.simpleName})")
                handleFailure(action, error.message ?: "操作失败，请重试")
            } finally {
                if (running == action) running = null
                operation = null
            }
        }
    }

    private fun requirementsFor(action: PendingAction): List<Requirement> = when (action) {
        is PendingAction.LiveScan -> readiness.missingForScan(
            mutableState.value.useRandomBeijingLocation
        )
        is PendingAction.LiveRefresh, is PendingAction.SnapshotQuery,
        is PendingAction.FetchPasswords -> readiness.missingForInternet()
        is PendingAction.Connect -> readiness.missingForConnection(
            mutableState.value.useRandomBeijingLocation
        )
    }

    private fun renderBlocked(action: PendingAction, missing: List<Requirement>) {
        mutableState.update { current ->
            when (action) {
                is PendingAction.LiveScan -> current.copy(
                    nearby = NearbyState.Blocked(missing, action.previous)
                )
                is PendingAction.LiveRefresh -> current.copy(
                    nearby = NearbyState.Blocked(missing, action.result)
                )
                is PendingAction.SnapshotQuery -> current.copy(
                    snapshotDetail = current.snapshotDetail?.takeIf {
                        it.snapshot.id == action.snapshotId
                    }?.copy(query = SnapshotQueryState.Blocked(missing, action.previous))
                )
                is PendingAction.FetchPasswords -> current.copy(
                    connection = ConnectionState.Blocked(action.request, missing)
                )
                is PendingAction.Connect -> current.copy(
                    connection = ConnectionState.Blocked(
                        action.selection.request, missing, action.selection
                    )
                )
            }
        }
    }

    private suspend fun scanLive(action: PendingAction.LiveScan) = coroutineScope {
        connector.release()
        mutableState.update {
            it.copy(connection = ConnectionState.Idle,
                nearby = NearbyState.Scanning(action.previous))
        }
        // 随机坐标模式下查询时会整体替换定位，直接用占位坐标，避免定位失败阻塞扫描
        val randomize = mutableState.value.useRandomBeijingLocation
        val networksTask = async { scanner.scan(randomLocation = randomize) }
        val locationTask = async {
            if (randomize) dev.wifilite.GeoPoint(0.0, 0.0, 0.0) else scanner.currentLocation()
        }
        val networks = networksTask.await()
        mutableState.update { current ->
            if (current.nearby is NearbyState.Scanning) {
                current.copy(nearby = NearbyState.Locating(networks.size, action.previous))
            } else current
        }
        val location = locationTask.await()
        val capturedAt = System.currentTimeMillis()
        val environment = WifiEnvironment(location, capturedAt, networks)
        if (networks.isEmpty()) {
            mutableState.update {
                it.copy(nearby = NearbyState.Results(EnvironmentResult(environment, emptyList())))
            }
            return@coroutineScope
        }
        mutableState.update {
            it.copy(nearby = NearbyState.Querying(environment, action.previous))
        }
        val result = queryEnvironment(environment, action.previous?.filter ?: NetworkFilter.ALL)
        mutableState.update { it.copy(nearby = NearbyState.Results(result)) }
    }

    private suspend fun refreshLive(action: PendingAction.LiveRefresh) {
        mutableState.update {
            it.copy(nearby = NearbyState.Querying(action.result.environment, action.result))
        }
        val result = queryEnvironment(action.result.environment, action.result.filter)
        mutableState.update { it.copy(nearby = NearbyState.Results(result)) }
    }

    private suspend fun querySnapshot(action: PendingAction.SnapshotQuery) {
        val detail = mutableState.value.snapshotDetail?.takeIf {
            it.snapshot.id == action.snapshotId
        } ?: error("快照已经不存在")
        mutableState.update { current ->
            current.copy(snapshotDetail = detail.copy(query = SnapshotQueryState.Querying(action.previous)))
        }
        val environment = detail.snapshot.asEnvironment()
        val result = queryEnvironment(environment, action.previous?.filter ?: NetworkFilter.ALL)
        mutableState.update { current ->
            val currentDetail = current.snapshotDetail
            if (currentDetail?.snapshot?.id != action.snapshotId) current
            else current.copy(snapshotDetail = currentDetail.copy(query = SnapshotQueryState.Results(result)))
        }
    }

    private suspend fun queryEnvironment(
        environment: WifiEnvironment,
        filter: NetworkFilter
    ): EnvironmentResult {
        val statuses = protocol.queryStatus(environment.networks, requestLocation(environment.location))
            .associateBy { it.bssid }
        return EnvironmentResult(
            environment,
            environment.networks.map { network ->
                NetworkItem(network, statuses[network.bssid.lowercase()]?.hasPassword)
            },
            filter
        )
    }

    private fun fetchPasswords(source: EnvironmentSource, bssid: String) {
        val result = when (source) {
            EnvironmentSource.Live -> currentLiveResult()
            is EnvironmentSource.Snapshot -> currentSnapshotResult(source.id)
        } ?: return
        val item = result.items.firstOrNull { it.network.bssid == bssid } ?: return
        if (item.hasSharedPassword != true) return
        val request = NetworkRequestContext(
            UUID.randomUUID().toString(), source, result.environment, item.network
        )
        enqueue(PendingAction.FetchPasswords(request))
    }

    private suspend fun fetchPasswordCandidates(action: PendingAction.FetchPasswords) {
        mutableState.update { it.copy(connection = ConnectionState.FetchingPasswords(action.request)) }
        val candidates = protocol.fetchPasswords(
            action.request.network,
            action.request.environment.networks,
            requestLocation(action.request.environment.location)
        )
        val selection = PasswordSelection(action.request, candidates)
        mutableState.update { current ->
            val activeId = when (val connection = current.connection) {
                is ConnectionState.FetchingPasswords -> connection.request.id
                else -> null
            }
            if (activeId == action.request.id) current.copy(
                connection = ConnectionState.ChoosingPassword(selection)
            ) else current
        }
    }

    private fun connectSelectedPassword() {
        val selection = when (val connection = mutableState.value.connection) {
            is ConnectionState.ChoosingPassword -> connection.selection
            is ConnectionState.Blocked -> connection.selection
            else -> null
        } ?: return
        enqueue(PendingAction.Connect(selection))
    }

    private suspend fun connect(action: PendingAction.Connect) {
        val selection = action.selection
        mutableState.update { it.copy(connection = ConnectionState.AwaitingSystem(selection)) }
        connector.request(selection.request.network, selection.selected.password) { event ->
            mutableState.update { current ->
                val active = current.connection
                val activeSelection = when (active) {
                    is ConnectionState.AwaitingSystem -> active.selection
                    is ConnectionState.Connected -> active.selection
                    else -> null
                }
                if (activeSelection?.request?.id != selection.request.id) return@update current
                current.copy(connection = when (event) {
                    ConnectionEvent.Available -> ConnectionState.Connected(selection)
                    ConnectionEvent.Unavailable -> ConnectionState.Failed(
                        selection.request, "系统未能连接，网络可能不在附近或确认已取消", selection
                    )
                    ConnectionEvent.Lost -> ConnectionState.Failed(
                        selection.request, "与 ${selection.request.network.ssid} 的连接已断开", selection
                    )
                })
            }
        }
    }

    private fun selectPassword(index: Int) {
        mutableState.update { current ->
            val choosing = current.connection as? ConnectionState.ChoosingPassword
                ?: return@update current
            if (index !in choosing.selection.candidates.indices) return@update current
            current.copy(connection = choosing.copy(
                selection = choosing.selection.copy(selectedIndex = index)
            ))
        }
    }

    private fun retryPasswordFetch() {
        val failed = mutableState.value.connection as? ConnectionState.Failed ?: return
        enqueue(PendingAction.FetchPasswords(failed.request))
    }

    private fun returnToPasswordSelection() {
        val failed = mutableState.value.connection as? ConnectionState.Failed ?: return
        val selection = failed.selection ?: return
        mutableState.update { it.copy(connection = ConnectionState.ChoosingPassword(selection)) }
    }

    private fun dismissConnection() {
        when (mutableState.value.connection) {
            is ConnectionState.FetchingPasswords -> cancelConnectionOperation()
            is ConnectionState.AwaitingSystem, is ConnectionState.Blocked -> {
                pending = pending?.takeUnless { it is PendingAction.FetchPasswords || it is PendingAction.Connect }
                connector.release()
            }
            else -> Unit
        }
        mutableState.update { it.copy(connection = ConnectionState.Idle) }
    }

    private fun cancelConnectionOperation() {
        if (running is PendingAction.FetchPasswords) operation?.cancel()
        if (pending is PendingAction.FetchPasswords) pending = null
        connector.release()
    }

    private fun cancelOperation() {
        val action = running ?: pending ?: return
        pending = null
        resolvingScanRequirement = null
        operation?.cancel()
        operation = null
        running = null
        restore(action)
    }

    private fun restore(action: PendingAction) {
        mutableState.update { current ->
            when (action) {
                is PendingAction.LiveScan -> current.copy(nearby = action.previous?.let {
                    NearbyState.Results(it)
                } ?: NearbyState.Idle)
                is PendingAction.LiveRefresh -> current.copy(nearby = NearbyState.Results(action.result))
                is PendingAction.SnapshotQuery -> current.copy(snapshotDetail = current.snapshotDetail?.copy(
                    query = action.previous?.let { SnapshotQueryState.Results(it) } ?: SnapshotQueryState.Idle
                ))
                is PendingAction.FetchPasswords -> current.copy(connection = ConnectionState.Idle)
                is PendingAction.Connect -> current.copy(
                    connection = ConnectionState.ChoosingPassword(action.selection)
                )
            }
        }
    }

    private fun handleFailure(action: PendingAction, reason: String) {
        mutableState.update { current ->
            when (action) {
                is PendingAction.LiveScan -> {
                    val stage = when (current.nearby) {
                        is NearbyState.Locating -> OperationStage.LOCATING
                        is NearbyState.Querying -> OperationStage.QUERYING
                        else -> OperationStage.SCANNING
                    }
                    current.copy(nearby = NearbyState.Failure(stage, reason, action.previous))
                }
                is PendingAction.LiveRefresh -> current.copy(
                    nearby = NearbyState.Failure(OperationStage.QUERYING, reason, action.result)
                )
                is PendingAction.SnapshotQuery -> current.copy(snapshotDetail = current.snapshotDetail?.copy(
                    query = SnapshotQueryState.Failure(reason, action.previous)
                ))
                is PendingAction.FetchPasswords -> current.copy(
                    connection = ConnectionState.Failed(action.request, reason)
                )
                is PendingAction.Connect -> current.copy(
                    connection = ConnectionState.Failed(action.selection.request, reason, action.selection)
                )
            }
        }
    }

    private fun updateLiveFilter(filter: NetworkFilter) {
        mutableState.update { current ->
            val results = current.nearby as? NearbyState.Results ?: return@update current
            current.copy(nearby = NearbyState.Results(results.result.copy(filter = filter)))
        }
    }

    private fun updateSnapshotFilter(filter: NetworkFilter) {
        mutableState.update { current ->
            val detail = current.snapshotDetail ?: return@update current
            val results = detail.query as? SnapshotQueryState.Results ?: return@update current
            current.copy(snapshotDetail = detail.copy(
                query = SnapshotQueryState.Results(results.result.copy(filter = filter))
            ))
        }
    }

    private fun currentLiveResult(): EnvironmentResult? = when (val nearby = mutableState.value.nearby) {
        is NearbyState.Results -> nearby.result
        is NearbyState.Blocked -> nearby.previous
        is NearbyState.Scanning -> nearby.previous
        is NearbyState.Locating -> nearby.previous
        is NearbyState.Querying -> nearby.previous
        is NearbyState.Failure -> nearby.previous
        NearbyState.Idle -> null
    }

    private fun currentSnapshotResult(snapshotId: String): EnvironmentResult? {
        val detail = mutableState.value.snapshotDetail?.takeIf { it.snapshot.id == snapshotId } ?: return null
        return when (val query = detail.query) {
            is SnapshotQueryState.Results -> query.result
            is SnapshotQueryState.Blocked -> query.previous
            is SnapshotQueryState.Querying -> query.previous
            is SnapshotQueryState.Failure -> query.previous
            SnapshotQueryState.Idle -> null
        }
    }

    private fun openSnapshot(id: String) {
        val snapshot = libraryItems().firstOrNull { it.id == id } ?: return
        mutableState.update {
            it.copy(destination = Destination.SNAPSHOTS,
                snapshotDetail = SnapshotDetailState(snapshot), overlay = null)
        }
    }

    private fun closeSnapshot() {
        if (pending is PendingAction.SnapshotQuery) pending = null
        if (running is PendingAction.SnapshotQuery) {
            operation?.cancel()
            operation = null
            running = null
        }
        mutableState.update { it.copy(snapshotDetail = null) }
    }

    private fun queryOpenSnapshot() {
        val detail = mutableState.value.snapshotDetail ?: return
        val previous = currentSnapshotResult(detail.snapshot.id)
        enqueue(PendingAction.SnapshotQuery(detail.snapshot.id, previous))
    }

    private fun openSaveSnapshot() {
        val result = (mutableState.value.nearby as? NearbyState.Results)?.result ?: return
        val name = "环境快照 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            .format(Date(result.environment.capturedAt))
        mutableState.update { it.copy(overlay = OverlayState.SaveSnapshot(result, name)) }
    }

    private fun saveSnapshot() {
        val overlay = mutableState.value.overlay as? OverlayState.SaveSnapshot ?: return
        if (storageJob?.isActive == true || overlay.name.isBlank()) return
        val currentItems = libraryItems()
        val snapshot = storage.create(
            overlay.result.environment.location,
            overlay.result.environment.networks,
            overlay.result.environment.capturedAt,
            overlay.name.trim()
        )
        val updated = (currentItems + snapshot).sortedByDescending { it.capturedAt }
        mutableState.update {
            it.copy(overlay = null, snapshotLibrary = SnapshotLibraryState.Writing(currentItems))
        }
        persistSnapshots(updated, "快照已保存")
    }

    private fun requestSnapshotDelete(id: String) {
        val snapshot = libraryItems().firstOrNull { it.id == id } ?: return
        mutableState.update { it.copy(overlay = OverlayState.ConfirmSnapshotDelete(snapshot)) }
    }

    private fun requestSnapshotRename(id: String) {
        val snapshot = libraryItems().firstOrNull { it.id == id } ?: return
        mutableState.update {
            it.copy(overlay = OverlayState.RenameSnapshot(snapshot.id, snapshot.name))
        }
    }

    private fun renameSnapshot() {
        val overlay = mutableState.value.overlay as? OverlayState.RenameSnapshot ?: return
        if (storageJob?.isActive == true || overlay.value.isBlank()) return
        val currentItems = libraryItems()
        if (currentItems.none { it.id == overlay.id }) return
        val updated = currentItems.map {
            if (it.id == overlay.id) it.copy(name = overlay.value.trim()) else it
        }
        mutableState.update {
            it.copy(overlay = null, snapshotLibrary = SnapshotLibraryState.Writing(currentItems))
        }
        persistSnapshots(updated, "快照已重命名")
    }

    private fun exportSnapshot(id: String) {
        val snapshot = libraryItems().firstOrNull { it.id == id } ?: return
        val safeName = snapshot.name
            .replace(Regex("[\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "环境快照" }
            .take(64)
        mutableEffects.tryEmit(
            WifiEffect.CreateJsonDocument("$safeName.json", storage.encode(snapshot))
        )
    }

    private fun importSnapshots(content: String) {
        if (storageJob?.isActive == true) {
            showSnackbar("快照正在写入，请稍后再试")
            return
        }
        val currentItems = libraryItems()
        mutableState.update {
            it.copy(snapshotLibrary = SnapshotLibraryState.Writing(currentItems))
        }
        storageJob = viewModelScope.launch {
            try {
                val decoded = withContext(Dispatchers.Default) { storage.decode(content) }
                if (decoded.isEmpty()) {
                    mutableState.update {
                        it.copy(snapshotLibrary = SnapshotLibraryState.Ready(currentItems))
                    }
                    showSnackbar("导入文件中没有快照")
                    return@launch
                }
                val imported = decoded.map { it.copy(id = UUID.randomUUID().toString()) }
                val updated = (currentItems + imported).sortedByDescending { it.capturedAt }
                storage.write(updated)
                mutableState.update {
                    it.copy(snapshotLibrary = SnapshotLibraryState.Ready(updated))
                }
                showSnackbar("已导入 ${imported.size} 个快照")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update {
                    it.copy(
                        snapshotLibrary = SnapshotLibraryState.Failure(
                            "导入失败：${error.message ?: "JSON 格式无效"}",
                            currentItems
                        )
                    )
                }
            } finally {
                storageJob = null
            }
        }
    }

    private fun deleteSnapshot() {
        val overlay = mutableState.value.overlay as? OverlayState.ConfirmSnapshotDelete ?: return
        if (storageJob?.isActive == true) return
        val currentItems = libraryItems()
        val updated = currentItems.filterNot { it.id == overlay.snapshot.id }
        mutableState.update { current ->
            current.copy(
                overlay = null,
                snapshotDetail = current.snapshotDetail?.takeUnless {
                    it.snapshot.id == overlay.snapshot.id
                },
                snapshotLibrary = SnapshotLibraryState.Writing(currentItems)
            )
        }
        persistSnapshots(updated, "快照已删除")
    }

    private fun persistSnapshots(updated: List<EnvironmentSnapshot>, success: String) {
        storageJob = viewModelScope.launch {
            try {
                storage.write(updated)
                mutableState.update { current ->
                    val refreshedDetail = current.snapshotDetail?.let { detail ->
                        updated.firstOrNull { it.id == detail.snapshot.id }?.let { snapshot ->
                            detail.copy(snapshot = snapshot)
                        } ?: detail
                    }
                    current.copy(
                        snapshotLibrary = SnapshotLibraryState.Ready(updated),
                        snapshotDetail = refreshedDetail
                    )
                }
                showSnackbar(success)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update {
                    it.copy(snapshotLibrary = SnapshotLibraryState.Failure(
                        error.message ?: "快照写入失败", libraryItems()
                    ))
                }
            } finally {
                storageJob = null
            }
        }
    }

    private fun loadSnapshots() {
        if (storageJob?.isActive == true) return
        val retained = libraryItems()
        mutableState.update { it.copy(snapshotLibrary = SnapshotLibraryState.Loading) }
        storageJob = viewModelScope.launch {
            try {
                mutableState.update { it.copy(snapshotLibrary = SnapshotLibraryState.Ready(storage.load())) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(snapshotLibrary = SnapshotLibraryState.Failure(
                    error.message ?: "快照读取失败", retained
                )) }
            } finally {
                storageJob = null
            }
        }
    }

    private fun libraryItems(): List<EnvironmentSnapshot> = when (
        val library = mutableState.value.snapshotLibrary
    ) {
        is SnapshotLibraryState.Ready -> library.items
        is SnapshotLibraryState.Writing -> library.items
        is SnapshotLibraryState.Failure -> library.retained
        SnapshotLibraryState.Loading -> emptyList()
    }

    private fun applyIdentity() {
        val editor = mutableState.value.overlay as? OverlayState.EditIdentity ?: return
        val identity = editor.value
        identities.set(identity)
        protocol.resetSession()
        mutableState.update { current ->
            current.copy(
                identity = identity,
                overlay = null,
                nearby = clearLiveStatuses(current.nearby),
                snapshotDetail = current.snapshotDetail?.let { detail ->
                    detail.copy(query = when (val query = detail.query) {
                        is SnapshotQueryState.Results -> SnapshotQueryState.Results(
                            query.result.withoutStatuses()
                        )
                        else -> SnapshotQueryState.Idle
                    })
                }
            )
        }
        showSnackbar("用户标识已更新")
    }

    private fun requestLocation(actual: dev.wifilite.GeoPoint): dev.wifilite.GeoPoint {
        if (!mutableState.value.useRandomBeijingLocation) return actual
        // 以中国约 73°E..135°E、18°N..54°N 的包围框估算，
        // 两轴同时落入该宽高范围的概率约为 90%。
        val longitudeSigma = (135.0 - 116.0) / 1.6448536269514722
        val latitudeSigma = (54.0 - 39.0) / 1.6448536269514722
        while (true) {
            val longitude = 116.0 + locationRandom.nextGaussian() * longitudeSigma
            val latitude = 39.0 + locationRandom.nextGaussian() * latitudeSigma
            if (longitude in -180.0..180.0 && latitude in -90.0..90.0) {
                return dev.wifilite.GeoPoint(longitude, latitude, actual.altitude)
            }
        }
    }

    private fun clearLiveStatuses(state: NearbyState): NearbyState = when (state) {
        is NearbyState.Results -> NearbyState.Results(state.result.withoutStatuses())
        is NearbyState.Failure -> state.previous?.let {
            NearbyState.Results(it.withoutStatuses())
        } ?: NearbyState.Idle
        else -> NearbyState.Idle
    }

    private fun EnvironmentResult.withoutStatuses() = copy(
        items = items.map { it.copy(hasSharedPassword = null) }
    )

    private fun EnvironmentSnapshot.asEnvironment() = WifiEnvironment(location, capturedAt, networks)

    override fun onCleared() {
        operation?.cancel()
        storageJob?.cancel()
        connector.release()
    }

    private companion object { const val TAG = "WifiLite" }
}
