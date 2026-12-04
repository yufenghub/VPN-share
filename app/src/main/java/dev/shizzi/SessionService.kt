package dev.shizzi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class SessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller = TetherClient()
    private val notification by lazy { SessionNotification(this) }
    private val statusPoller = SessionStatusPoller(scope, controller)

    private val internalState get() = sessionState

    private var isStopping = false

    private var reportTo: AutomationCommand? = null

    private var startJob: Job? = null

    private var generation = 0

    private val sessionLock = Mutex()

    override fun onCreate() {
        super.onCreate()
        controller.onSessionLost = { scope.launch { handleSessionLost() } }
        liveService = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        commandSeq.incrementAndGet()
        val stopping = intent?.action == ACTION_STOP
        val current = internalState.value
        val initialState = when {
            current.isStopping || current.isBusy || current.status == UiStatus.CONNECTED -> current
            else -> SessionUiState(status = UiStatus.LOADING, isBusy = true, isStopping = stopping)
        }
        startForeground(
            NOTIFICATION_ID,
            notification.build(
                initialState,
                stopping || initialState.isStopping,
            ),
        )
        if (current.isStopping) return START_NOT_STICKY
        isStopping = stopping
        reportTo = intent?.getStringExtra(EXTRA_REPORT_AS)
            ?.let { runCatching { AutomationCommand.valueOf(it) }.getOrNull() }

        when {
            isStopping -> stopSession()
            else -> startSession()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startSession() {
        if (internalState.value.isBusy) {
            announceOutcome()
            return
        }
        val attempt = ++generation
        internalState.update {
            it.copy(isBusy = true, isStopping = false, status = UiStatus.LOADING, lastError = "", detail = "")
        }

        startJob = scope.launch {

            val settings = settingsStore().settings.first()

            val outcome = sessionLock.withLock {
                if (attempt != generation) return@launch
                runCatching { controller.start(settings.isLogging, VpnMode.ALWAYS) }
            }
            if (attempt != generation) return@launch

            outcome.exceptionOrNull()?.let { failure ->
                SessionLog.error(
                    "start failed in the app process: " +
                        "${failure.javaClass.name}: ${failure.message}",
                )
            }

            internalState.update { current -> current.applyOutcome(outcome) }
            publishState()
            announceOutcome()
            if (internalState.value.status == UiStatus.CONNECTED) followStatus()
            else finishForegroundSession()
        }
    }

    private fun followStatus() {
        val attempt = generation
        statusPoller.follow(
            isConnected = { attempt == generation && internalState.value.status == UiStatus.CONNECTED },
            onStatus = onStatus@ { outcome ->
                if (attempt != generation) return@onStatus
                internalState.update { current -> current.applyOutcome(outcome) }
                if (internalState.value.status == UiStatus.READY || internalState.value.status == UiStatus.ERROR) {
                    statusPoller.stop()
                    finishForegroundSession()
                } else publishState()
            },
        )
    }

    private fun finishForegroundSession() {
        if (internalState.value.status == UiStatus.ERROR) {
            publishState()
            stopForeground(STOP_FOREGROUND_DETACH)
        } else stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun settingsStore(): SettingsStore =
        (application as App).settingsStore

    private fun stopSession() {
        val stopped = ++generation

        val abandoned = startJob
        startJob = null

        statusPoller.stop()

        internalState.update {
            it.copy(isBusy = true, isStopping = true, status = UiStatus.LOADING, lastError = "")
        }

        publishState()

        scope.launch {

            abandoned?.cancelAndJoin()

            val outcome = sessionLock.withLock {
                val result = runCatching { controller.stop() }
                    .onFailure { SessionLog.error("teardown failed: ${it.message}") }

                controller.unbindAndStopDaemon()
                result
            }

            if (stopped != generation) return@launch
            isStopping = false
            internalState.update { current -> current.applyOutcome(outcome) }
            announceOutcome()

            finishForegroundSession()
        }
    }

    private fun handleSessionLost() {
        generation++
        startJob?.cancel()
        startJob = null
        statusPoller.stop()

        isStopping = false
        SessionLog.error("shell process died; recovering any downstream it left up")

        internalState.update {
            it.copy(
                isBusy = false,
                isStopping = false,
                status = UiStatus.ERROR,
                interfaceName = "",
                isVpnBound = false,
                isVpnBypassed = false,
                clientCount = 0,
                traffic = Traffic(),
                lastError = "Session ended unexpectedly — dropping the hotspot…",
            )
        }
        publishState()

        scope.launch {
            val problem = runCatching { controller.releaseOrphanedDownstream() }
                .getOrElse { failure -> "teardown failed: ${failure.message}" }

            when (problem) {
                null -> SessionLog.info("orphan recovery: hotspot dropped")
                else -> SessionLog.error("orphan recovery failed: $problem")
            }

            internalState.update { current ->
                current.copy(isBusy = false, isStopping = false, lastError = notification.describeLoss(problem))
            }
            finishForegroundSession()
        }
    }

    private fun announceOutcome() {
        val command = reportTo ?: return
        reportTo = null
        AutomationResult.announce(this, command, internalState.value)
    }

    private fun publishState() {
        notificationManager().notify(
            NOTIFICATION_ID,
            notification.build(internalState.value, isStopping),
        )
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    override fun onDestroy() {
        controller.onSessionLost = null
        controller.unbind()
        scope.cancel()
        liveService = null
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "dev.shizzi.STOP_SESSION"
        const val EXTRA_REPORT_AS = "reportAs"

        private val commandSeq = AtomicLong(0)

        val commandCount: Long get() = commandSeq.get()

        private val sessionState = MutableStateFlow(SessionUiState())

        val liveState: StateFlow<SessionUiState> = sessionState.asStateFlow()

        private var liveService: SessionService? = null

        val isRunning: Boolean get() = liveService != null

        val isSessionUp: Boolean get() = liveState.value.status == UiStatus.CONNECTED

        val isSessionBusy: Boolean get() = liveState.value.status == UiStatus.LOADING

        fun start(context: Context, reportAs: AutomationCommand? = null) {
            context.startForegroundService(
                Intent(context, SessionService::class.java).reporting(reportAs),
            )
        }

        fun stop(context: Context, reportAs: AutomationCommand? = null) {
            context.startForegroundService(
                Intent(context, SessionService::class.java)
                    .setAction(ACTION_STOP)
                    .reporting(reportAs),
            )
        }

        private fun Intent.reporting(command: AutomationCommand?): Intent = when (command) {
            null -> this
            else -> putExtra(EXTRA_REPORT_AS, command.name)
        }
    }
}
