package dev.shizzi

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class SessionViewModel(application: Application) : AndroidViewModel(application) {

    private val diagnostics = TetherClient()

    private val localState = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = localState.asStateFlow()

    private val compatibility = CompatibilityController(diagnostics, viewModelScope)
    val compatibilityState: StateFlow<CompatibilityState> = compatibility.state

    private val permissions = PermissionInspector(application)
    private val permissionRequest = PermissionRequest(application)

    private val localPermissions = MutableStateFlow(emptyList<PermissionStatus>())
    val permissionState: StateFlow<List<PermissionStatus>> = localPermissions.asStateFlow()

    private var sessionCollector: Job? = null
    private var syncedActiveSession = false

    init {
        refreshShizukuState()
        refreshPermissions()
        observeSession()
        viewModelScope.launch {
            dev.shizzi.adb.AdbAccess.state.collect { access ->
                refreshShizukuState()
                if (access.connected && !SessionService.isRunning && !SessionService.isSessionBusy && !syncedActiveSession) {
                    syncedActiveSession = true
                    val outcome = runCatching { diagnostics.status() }
                    val restored = SessionService.liveState.value.applyOutcome(outcome)
                    if (restored.status == UiStatus.CONNECTED && !SessionService.isRunning) {
                        runCatching { SessionService.start(getApplication()) }
                    }
                } else if (!access.connected) {
                    syncedActiveSession = false
                }
            }
        }
    }

    private fun observeSession() {
        if (sessionCollector?.isActive == true) return

        sessionCollector = viewModelScope.launch {
            SessionService.liveState.collect { session ->
                localState.update { local -> session.copy(shizukuState = local.shizukuState) }
            }
        }
    }

    fun refreshShizukuState() {
        localState.update { it.copy(shizukuState = ShizukuGate.currentState()) }
    }

    fun refreshPermissions() {
        localPermissions.value = permissions.observe()
    }

    fun openPermissionSettings(permission: AppPermission) {
        permissionRequest.open(permission)
    }

    fun toggle() {
        val context = getApplication<Application>()

        when {
            SessionService.isSessionUp -> SessionService.stop(context)
            else -> SessionService.start(context)
        }
    }

    fun cancel() {
        localState.update { it.asStopped() }
        SessionService.stop(getApplication())
    }

    fun checkCompatibility() = compatibility.check()

    override fun onCleared() {
        diagnostics.unbind()
        super.onCleared()
    }
}
