package tdg.oculuswirelessadb.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tdg.oculuswirelessadb.CapturePermissionActivity
import tdg.oculuswirelessadb.MainActivity
import tdg.oculuswirelessadb.BuildConfig
import tdg.oculuswirelessadb.capture.CaptureService
import tdg.oculuswirelessadb.capture.CaptureStateStore

class AgentService : Service() {

    companion object {
        const val ACTION_START = "tdg.oculuswirelessadb.agent.START"
        const val ACTION_STOP = "tdg.oculuswirelessadb.agent.STOP"
        const val ACTION_REQUEST_CAPTURE_START =
            "tdg.oculuswirelessadb.agent.REQUEST_CAPTURE_START"
        const val ACTION_REQUEST_CAPTURE_RESTART =
            "tdg.oculuswirelessadb.agent.REQUEST_CAPTURE_RESTART"
        const val ACTION_CANCEL_CAPTURE_RECOVERY =
            "tdg.oculuswirelessadb.agent.CANCEL_CAPTURE_RECOVERY"
        const val ACTION_RETRY_MANAGEMENT =
            "tdg.oculuswirelessadb.agent.RETRY_MANAGEMENT"

        private const val EXTRA_REASON = "reason"
        private const val EXTRA_OPERATION_ID = "operationId"
        private const val EXTRA_REQUEST_ORIGIN = "captureRequestOrigin"
        private const val EXTRA_REQUEST_PAUSE_GENERATION =
            "captureRequestPauseGeneration"
        private const val EXTRA_STOP_PAUSE_GENERATION =
            "stopPauseGeneration"

        private const val TAG = "MQ-Agent"
        private const val CHANNEL_ID = "multiquest_agent"
        private const val RECOVERY_CHANNEL_ID = "multiquest_recovery"
        private const val NOTIFICATION_ID = 24001

        const val RTSP_PORT = 8554

        private const val WATCHDOG_INTERVAL_MS = 10_000L
        private const val RECOVERY_COOLDOWN_MS = 20_000L
        private const val WAITING_PERMISSION_TIMEOUT_MS = 35_000L
        private const val STARTING_TIMEOUT_MS = 30_000L
        private const val RUNNING_GRACE_MS = 20_000L
        private const val STALE_RUNNING_FRAME_MS = 20_000L
        private const val ACTIVITY_LAUNCH_VERIFY_MS = 3_000L
        private const val TRANSPORT_REPAIR_VERIFY_MS = 15_000L

        private const val SERVICE_START_CHECK_DELAY_MS = 12_000L
        private const val SCREEN_ON_CHECK_DELAY_MS = 4_000L
        private const val IDLE_EXIT_CHECK_DELAY_MS = 5_000L
        private const val NETWORK_AVAILABLE_CHECK_DELAY_MS = 3_000L
        private const val ON_START_COMMAND_CHECK_DELAY_MS = 4_000L
        private const val APP_LAUNCH_GUARD_RECHECK_PADDING_MS = 500L

        private const val PRIORITY_AUTO = 10
        private const val PRIORITY_EVENT = 20
        private const val PRIORITY_EXPLICIT = 100

        fun start(context: Context) {
            val intent = Intent(context, AgentService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgentService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                context.stopService(Intent(context, AgentService::class.java))
            }
        }

        fun retryManagement(context: Context) {
            val intent = Intent(context, AgentService::class.java).apply {
                action = ACTION_RETRY_MANAGEMENT
            }
            ContextCompat.startForegroundService(context, intent)
        }

        internal fun requestCaptureStart(
            context: Context,
            reason: String,
            origin: CaptureRequestOrigin =
                CaptureRequestOrigin.MANAGER_COMMAND,
            acceptedPauseGeneration: Long? = null
        ): String {
            return enqueueCaptureRequest(
                context = context,
                action = ACTION_REQUEST_CAPTURE_START,
                operationType = AgentOperationStore.TYPE_CAPTURE_START,
                reason = reason,
                origin = origin,
                acceptedPauseGeneration =
                    acceptedPauseGeneration
            )
        }

        internal fun requestCaptureRestart(
            context: Context,
            reason: String,
            origin: CaptureRequestOrigin =
                CaptureRequestOrigin.MANAGER_COMMAND,
            acceptedPauseGeneration: Long? = null
        ): String {
            return enqueueCaptureRequest(
                context = context,
                action = ACTION_REQUEST_CAPTURE_RESTART,
                operationType = AgentOperationStore.TYPE_CAPTURE_RESTART,
                reason = reason,
                origin = origin,
                acceptedPauseGeneration =
                    acceptedPauseGeneration
            )
        }

        fun cancelCaptureRecovery(
            context: Context,
            reason: String,
            expectedStopGeneration: Long
        ) {
            val intent = Intent(context, AgentService::class.java).apply {
                action = ACTION_CANCEL_CAPTURE_RECOVERY
                putExtra(EXTRA_REASON, reason)
                putExtra(
                    EXTRA_STOP_PAUSE_GENERATION,
                    expectedStopGeneration
                )
            }

            AutoCapturePauseStore.runIfMutationCurrent(
                expectedStopGeneration
            ) {
                CaptureService.stop(context)
                CaptureStateStore.markStopped()
                try {
                    context.startService(intent)
                } catch (e: Exception) {
                    Log.e(
                        TAG,
                        "Capture stop cancellation dispatch failed. " +
                                "expectedStopGeneration=" +
                                "$expectedStopGeneration",
                        e
                    )
                }
            }
        }

        private fun enqueueCaptureRequest(
            context: Context,
            action: String,
            operationType: String,
            reason: String,
            origin: CaptureRequestOrigin,
            acceptedPauseGeneration: Long?
        ): String {
            val requestPauseGeneration =
                CaptureRequestSourcePolicy
                    .pauseGenerationForDispatch(
                        acceptedPauseGeneration =
                            acceptedPauseGeneration,
                        currentPauseGeneration =
                            AutoCapturePauseStore
                                .mutationGeneration()
                    )
            val operationId = AgentOperationStore.begin(
                type = operationType,
                reason = reason
            )

            val intent = Intent(context, AgentService::class.java).apply {
                this.action = action
                putExtra(EXTRA_REASON, reason)
                putExtra(EXTRA_OPERATION_ID, operationId)
                putExtra(
                    EXTRA_REQUEST_ORIGIN,
                    origin.wireValue
                )
                putExtra(
                    EXTRA_REQUEST_PAUSE_GENERATION,
                    requestPauseGeneration
                )
            }

            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                AgentOperationStore.fail(
                    operationId,
                    e.message ?: "agent_service_start_failed",
                    retryable = true
                )
            }

            return operationId
        }
    }

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recoveryMutex = Mutex()
    private val scheduleLock = Any()

    private lateinit var httpServer: SimpleStatusHttpServer
    private lateinit var nsdAdvertiser: AgentNsdAdvertiser

    @Volatile
    private var statusPort: Int = 0
    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pendingNsdReregisterRunnable: Runnable? = null
    private val networkSessionTracker =
        AgentNetworkSessionTracker<Network>()
    private val httpStartLock = Any()
    private var httpStartJob: Job? = null
    @Volatile
    private var serviceActive = false

    @Volatile
    private var lastRecoveryAtElapsedMs: Long = 0L

    @Volatile
    private var lastTransportRepairAtElapsedMs: Long = 0L

    @Volatile
    private var lastTransportRepairStreamGeneration: Int = 0

    @Volatile
    private var lastTransportRepairFrameCount: Long = 0L

    @Volatile
    private var transportRepairAwaitingHealthyFrame: Boolean = false

    private var pendingRecoveryJob: Job? = null
    private var pendingRecoveryDueAtElapsedMs: Long = Long.MAX_VALUE
    private var pendingRecoveryPriority: Int = Int.MIN_VALUE
    private var pendingRecoveryOperationId: String = ""
    private var pendingRecoveryToken: Long = 0L

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    tdg.oculuswirelessadb.capture.ClassroomDisplay.end("screen_off")
                    LessonBatterySession.clear()
                    AgentPowerEventStore.recordScreen(
                        "SCREEN_OFF",
                        SystemClock.elapsedRealtime()
                    )
                    Log.i(TAG, "화면 꺼짐 감지 - 캡처를 즉시 끊지 않고 상태를 보존합니다")
                    KeepAliveController.acquire(applicationContext)

                    try {
                        LastLaunchedAppStore.prepareForSleep(
                            applicationContext,
                            "SCREEN_OFF"
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "prepareForSleep failed", e)
                    }
                }

                Intent.ACTION_SCREEN_ON -> {
                    AgentPowerEventStore.recordScreen(
                        "SCREEN_ON",
                        SystemClock.elapsedRealtime()
                    )
                    Log.i(TAG, "화면 켜짐 감지 - 캡처 상태 확인 예약")
                    KeepAliveController.acquire(applicationContext)
                    scheduleRecovery(
                        reason = "SCREEN_ON",
                        delayMs = SCREEN_ON_CHECK_DELAY_MS,
                        priority = PRIORITY_EVENT
                    )
                }

                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return

                    val idle = try {
                        val pm =
                            getSystemService(Context.POWER_SERVICE)
                                as PowerManager
                        pm.isDeviceIdleMode
                    } catch (e: Exception) {
                        AgentPowerEventStore.recordDeviceIdle(
                            "DEVICE_IDLE_SAMPLE_FAILED",
                            SystemClock.elapsedRealtime()
                        )
                        Log.w(
                            TAG,
                            "Device-idle event state sample failed",
                            e
                        )
                        return
                    }

                    AgentPowerEventStore.recordDeviceIdle(
                        if (idle) {
                            "DEVICE_IDLE_ENTER"
                        } else {
                            "DEVICE_IDLE_EXIT"
                        },
                        SystemClock.elapsedRealtime()
                    )
                    if (idle) {
                        Log.i(TAG, "딥슬립 진입 감지 - 세션을 강제로 끊지 않습니다")
                    } else {
                        Log.i(TAG, "딥슬립 해제 감지 - 캡처 상태 확인 예약")
                        scheduleRecovery(
                            reason = "DEVICE_IDLE_EXIT",
                            delayMs = IDLE_EXIT_CHECK_DELAY_MS,
                            priority = PRIORITY_EVENT
                        )
                    }
                }

                Intent.ACTION_POWER_CONNECTED -> {
                    AgentPowerEventStore.recordPower(
                        "POWER_CONNECTED",
                        SystemClock.elapsedRealtime()
                    )
                }

                Intent.ACTION_POWER_DISCONNECTED -> {
                    AgentPowerEventStore.recordPower(
                        "POWER_DISCONNECTED",
                        SystemClock.elapsedRealtime()
                    )
                }

                Intent.ACTION_BATTERY_LOW -> {
                    AgentPowerEventStore.recordPower(
                        "BATTERY_LOW",
                        SystemClock.elapsedRealtime()
                    )
                }

                Intent.ACTION_BATTERY_OKAY -> {
                    AgentPowerEventStore.recordPower(
                        "BATTERY_OKAY",
                        SystemClock.elapsedRealtime()
                    )
                }

                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    AgentPowerEventStore.recordPower(
                        "POWER_SAVE_MODE_CHANGED",
                        SystemClock.elapsedRealtime()
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceActive = true
        tdg.oculuswirelessadb.capture.ClassroomDisplay.agentActive = true

        createNotificationChannels()
        startAsForeground("MultiQuest Agent 실행 중")

        KeepAliveController.acquire(applicationContext)
        acquireMulticastLock()

        try {
            httpServer = SimpleStatusHttpServer(
                applicationContext,
                RTSP_PORT,
                scope
            )
            nsdAdvertiser = AgentNsdAdvertiser(applicationContext)
        } catch (e: Exception) {
            Log.e(TAG, "Management runtime create failed", e)
            AgentManagementState.markHttpFailed(e)
            return
        }

        registerNetworkCallback()
        registerPowerReceiver()
        startWatchdog()
        requestHttpServerStart("SERVICE_CREATE")

        scheduleRecovery(
            reason = "SERVICE_START",
            delayMs = SERVICE_START_CHECK_DELAY_MS,
            priority = PRIORITY_AUTO
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_REQUEST_CAPTURE_START -> {
                handleExplicitCaptureRequest(
                    intent = intent,
                    restart = false
                )
            }

            ACTION_REQUEST_CAPTURE_RESTART -> {
                handleExplicitCaptureRequest(
                    intent = intent,
                    restart = true
                )
            }

            ACTION_CANCEL_CAPTURE_RECOVERY -> {
                val expectedStopGeneration =
                    intent.getLongExtra(
                        EXTRA_STOP_PAUSE_GENERATION,
                        Long.MIN_VALUE
                    )
                val currentPauseGeneration =
                    AutoCapturePauseStore.mutationGeneration()
                val cancellationCurrent =
                    CaptureRequestSourcePolicy
                        .isStopCancellationCurrent(
                            expectedStopGeneration,
                            currentPauseGeneration
                        )

                if (!cancellationCurrent) {
                    Log.i(
                        TAG,
                        "Stale capture stop cancellation ignored. " +
                                "expectedStopGeneration=" +
                                "$expectedStopGeneration " +
                                "currentPauseGeneration=" +
                                "$currentPauseGeneration"
                    )
                } else {
                    AutoCapturePauseStore.runIfMutationCurrent(
                        expectedStopGeneration
                    ) {
                        val pendingOperationId =
                            cancelPendingRecovery()
                        if (pendingOperationId.isNotBlank()) {
                            AgentOperationStore.cancel(
                                pendingOperationId,
                                "explicit_capture_stop"
                            )
                        }
                        CapturePermissionActivity
                            .finishCurrentForUiDisable()
                        CaptureRecoveryManager.cancelActive()?.let { result ->
                            AgentOperationStore.cancel(
                                result.session.operationId,
                                "explicit_capture_stop"
                            )
                        }
                        CaptureStateStore.markStopped()
                        Log.i(
                            TAG,
                            "Capture recovery cancelled by explicit stop. " +
                                "reason=${
                                    intent.getStringExtra(
                                        EXTRA_REASON
                                    ).orEmpty()
                                } " +
                                "stopPauseGeneration=" +
                                "$expectedStopGeneration"
                        )
                    }
                }
            }

            ACTION_RETRY_MANAGEMENT -> {
                requestHttpServerStart("MANUAL_RETRY")
                scheduleNsdReregister()
            }

            else -> {
                KeepAliveController.acquire(applicationContext)
                requestHttpServerStart("ON_START_COMMAND")

                if (!isCaptureHealthy()) {
                    scheduleRecovery(
                        reason = "ON_START_COMMAND",
                        delayMs = ON_START_COMMAND_CHECK_DELAY_MS,
                        priority = PRIORITY_AUTO
                    )
                }
            }
        }

        return START_STICKY
    }

    private fun handleExplicitCaptureRequest(
        intent: Intent,
        restart: Boolean
    ) {
        val operationId =
            intent.getStringExtra(EXTRA_OPERATION_ID).orEmpty()
        val origin = CaptureRequestOrigin.decode(
            intent.getStringExtra(EXTRA_REQUEST_ORIGIN)
        )
        val expectedPauseGeneration = intent.getLongExtra(
            EXTRA_REQUEST_PAUSE_GENERATION,
            Long.MIN_VALUE
        )
        val currentPauseGeneration =
            AutoCapturePauseStore.mutationGeneration()

        if (
            !CaptureRequestSourcePolicy.canProcessServiceRequest(
                origin = origin,
                operationPending =
                    AgentOperationStore.isPending(operationId),
                expectedPauseGeneration =
                    expectedPauseGeneration,
                currentPauseGeneration =
                    currentPauseGeneration
            )
        ) {
            if (
                operationId.isNotBlank() &&
                AgentOperationStore.isPending(operationId)
            ) {
                AgentOperationStore.cancel(
                    operationId,
                    "capture_request_stale_or_untrusted"
                )
            }
            Log.w(
                TAG,
                "Capture request rejected before resume. " +
                        "origin=${origin.wireValue} " +
                        "operationId=$operationId " +
                        "expectedPauseGeneration=" +
                        "$expectedPauseGeneration " +
                        "currentPauseGeneration=" +
                        "$currentPauseGeneration"
            )
            return
        }

        val resumedGeneration =
            AutoCapturePauseStore.resumeIfMutationCurrent(
                context = applicationContext,
                expectedGeneration = expectedPauseGeneration
            )

        if (resumedGeneration == null) {
            AgentOperationStore.cancel(
                operationId,
                "capture_pause_changed_before_resume"
            )
            return
        }

        val reason = intent.getStringExtra(EXTRA_REASON)
            .orEmpty()
            .ifBlank {
                if (restart) {
                    "EXPLICIT_CAPTURE_RESTART"
                } else {
                    "EXPLICIT_CAPTURE_START"
                }
            }

        scheduleRecovery(
            reason = reason,
            delayMs = 0L,
            operationId = operationId,
            restart = restart,
            priority = PRIORITY_EXPLICIT,
            addJitter = false,
            requestOrigin = origin
        )
    }

    private fun requestHttpServerStart(reason: String) {
        if (!::httpServer.isInitialized || !serviceActive) {
            return
        }

        synchronized(httpStartLock) {
            if (httpStartJob?.isActive == true) {
                return
            }

            httpStartJob = scope.launch(Dispatchers.IO) {
                startHttpServerWithRetry(reason)
            }
        }
    }

    private suspend fun startHttpServerWithRetry(reason: String) {
        if (
            httpServer.isRunning &&
            statusPort in 1..65535
        ) {
            if (publishHttpReady(statusPort)) {
                scheduleNsdReregister()
            }
            return
        }

        AgentManagementState.markHttpStarting()
        var failureCount = 0

        while (scope.isActive) {
            try {
                val port = httpServer.start()
                if (!publishHttpReady(port)) {
                    httpServer.stop()
                    return
                }
                updateNotification(
                    "MultiQuest Agent 실행 중",
                    highPriority = false
                )
                scheduleNsdReregister()
                Log.i(
                    TAG,
                    "Management HTTP ready. reason=$reason port=$port"
                )
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failureCount++
                if (!publishHttpFailure(e, failureCount)) {
                    return
                }
                Log.e(
                    TAG,
                    "HTTP server start failed. reason=$reason " +
                        "attempt=$failureCount",
                    e
                )

                if (
                    !AgentHttpRetryPolicy.isRetryable(e) ||
                    AgentHttpRetryPolicy.isBudgetExhausted(
                        failureCount
                    )
                ) {
                    if (!publishHttpPermanentFailure(e)) {
                        return
                    }
                    updateNotification(
                        "HTTP 서버 시작 실패 - 연결 다시 시도 필요",
                        highPriority = true
                    )
                    return
                }

                val delayMs =
                    AgentHttpRetryPolicy.nextDelayMs(failureCount)
                updateNotification(
                    "연결 다시 시도 중 (${delayMs / 1_000}초)",
                    highPriority = true
                )
                delay(delayMs)
            }
        }

    }

    private fun publishHttpReady(port: Int): Boolean {
        synchronized(httpStartLock) {
            if (!serviceActive || !scope.isActive) {
                AgentManagementState.markHttpStopped()
                return false
            }
            statusPort = port
            AgentManagementState.markHttpReady(port)
            return true
        }
    }

    private fun publishHttpFailure(
        error: Throwable,
        failureCount: Int
    ): Boolean {
        synchronized(httpStartLock) {
            if (!serviceActive || !scope.isActive) {
                AgentManagementState.markHttpStopped()
                return false
            }
            AgentManagementState.markHttpRetrying(
                failure = error,
                failureCount = failureCount
            )
            return true
        }
    }

    private fun publishHttpPermanentFailure(
        error: Throwable
    ): Boolean {
        synchronized(httpStartLock) {
            if (!serviceActive || !scope.isActive) {
                AgentManagementState.markHttpStopped()
                return false
            }
            AgentManagementState.markHttpFailed(error)
            return true
        }
    }

    private fun refreshStoppedLocks() {
        if (!serviceActive) return
        val revision = AutoCapturePauseStore.mutationGeneration()
        val manual = AutoCapturePauseStore.isExplicitlyStopped(applicationContext)
        if (!manual) {
            KeepAliveController.restoreAfterIdle(applicationContext)
            return
        }
        val snapshot = CaptureStateStore.snapshot()
        val power = currentPowerState()
        val guarded = AppLaunchGuard.isActive()
        // Pause store precedes the lock controller. Never take these monitors in reverse.
        if (!AutoCapturePauseStore.runIfMutationCurrent(revision) {
                KeepAliveController.reconcileStopped(
                    applicationContext, revision, manual,
                    snapshot.state == CaptureStateStore.STATE_STOPPED, snapshot.rtspClientCount,
                    CaptureService.isServiceAlive, CaptureService.isCleanupInProgress,
                    power.first, power.second, guarded
                )
            }) {
            KeepAliveController.restoreAfterIdle(applicationContext)
        }
    }

    private fun startWatchdog() {
        scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                mainHandler.post {
                    if (serviceActive) tdg.oculuswirelessadb.capture.ClassroomDisplay.tick(applicationContext)
                }
                val paused = AutoCapturePauseStore.isPaused(applicationContext)
                if ((paused || KeepAliveController.needsIdleRestore()) &&
                    (BuildConfig.MQ_POWER == "balanced" || BuildConfig.MQ_POWER == "eco")) {
                    mainHandler.post { refreshStoppedLocks() }
                }

                if (paused) {
                    scheduleAfterPauseIfFinite("WATCHDOG_PAUSE")
                    continue
                }

                if (AppLaunchGuard.isActive()) {
                    Log.d(
                        TAG,
                        "와치독: StoryWing 앱 실행 보호 구간 - 캡처 Activity 실행 스킵. " +
                                "package=${AppLaunchGuard.packageName()} " +
                                "remainingMs=${AppLaunchGuard.remainingMs()}"
                    )
                    continue
                }

                KeepAliveController.acquire(applicationContext)

                val power = currentPowerState()
                if (!power.first || power.second) {
                    continue
                }

                observeSuccessfulTransportRepair()

                if (attemptTransportRepair()) {
                    continue
                }

                if (shouldForceRefreshCapture()) {
                    scheduleRecovery(
                        reason = "WATCHDOG",
                        delayMs = 0L,
                        priority = PRIORITY_AUTO
                    )
                }
            }
        }
    }

    private fun shouldForceRefreshCapture(): Boolean {
        if (AppLaunchGuard.isActive()) {
            return false
        }

        val snapshot = CaptureStateStore.snapshot()

        return when (snapshot.state) {
            CaptureStateStore.STATE_WAITING_PERMISSION -> {
                snapshot.stateDurationMs >= WAITING_PERMISSION_TIMEOUT_MS
            }

            CaptureStateStore.STATE_STARTING -> {
                snapshot.stateDurationMs >= STARTING_TIMEOUT_MS
            }

            CaptureStateStore.STATE_RUNNING -> {
                when {
                    !CaptureService.isServiceAlive -> true
                    snapshot.rtspClientCount <= 0 &&
                        snapshot.encodedFrameCount > 0L -> false
                    snapshot.stateDurationMs < RUNNING_GRACE_MS -> false
                    snapshot.frameAgeMs < 0L -> true
                    snapshot.frameAgeMs > STALE_RUNNING_FRAME_MS -> {
                        snapshot.streamGeneration !=
                                lastTransportRepairStreamGeneration ||
                            SystemClock.elapsedRealtime() -
                            lastTransportRepairAtElapsedMs >=
                            TRANSPORT_REPAIR_VERIFY_MS
                    }
                    else -> false
                }
            }

            CaptureStateStore.STATE_IDLE,
            CaptureStateStore.STATE_STOPPED,
            CaptureStateStore.STATE_ERROR,
            CaptureStateStore.STATE_FROZEN,
            "" -> {
                !CaptureService.isCleanupInProgress &&
                    !CaptureHealthPolicy
                        .requiresUserAction(
                            snapshot.lastErrorMessage
                        )
            }

            else -> !CaptureService.isServiceAlive
        }
    }

    private fun isCaptureHealthy(): Boolean {
        val snapshot = CaptureStateStore.snapshot()
        return CaptureHealthPolicy.isEncoderHealthy(
            evidence = CaptureHealthEvidence(
                serviceAlive = CaptureService.isServiceAlive,
                streamRunning =
                    snapshot.state ==
                        CaptureStateStore.STATE_RUNNING,
                encodedFrameCount =
                    snapshot.encodedFrameCount,
                frameAgeMs = snapshot.frameAgeMs,
                rtspClientCount =
                    snapshot.rtspClientCount,
                staticFrameReplayAgeMs =
                    snapshot.staticFrameReplayAgeMs
            ),
            maxFrameAgeMs = STALE_RUNNING_FRAME_MS
        )
    }

    private fun attemptTransportRepair(): Boolean {
        val snapshot = CaptureStateStore.snapshot()
        if (
            !CaptureService.isServiceAlive ||
            CaptureService.isCleanupInProgress ||
            snapshot.state != CaptureStateStore.STATE_RUNNING ||
            snapshot.stateDurationMs < RUNNING_GRACE_MS ||
            snapshot.encodedFrameCount <= 0L ||
            snapshot.rtspClientCount <= 0 ||
            snapshot.frameAgeMs <= STALE_RUNNING_FRAME_MS
        ) {
            return false
        }

        if (
            snapshot.streamGeneration ==
                    lastTransportRepairStreamGeneration &&
            snapshot.encodedFrameCount <=
                    lastTransportRepairFrameCount
        ) {
            return false
        }

        if (
            !CaptureService.requestTransportRepair(
                context = applicationContext,
                streamGeneration = snapshot.streamGeneration,
                reason = "WATCHDOG"
            )
        ) {
            return false
        }

        lastTransportRepairAtElapsedMs =
            SystemClock.elapsedRealtime()
        lastTransportRepairStreamGeneration =
            snapshot.streamGeneration
        lastTransportRepairFrameCount =
            snapshot.encodedFrameCount
        transportRepairAwaitingHealthyFrame = true

        CaptureRecoveryDiagnostics.record(
            context = applicationContext,
            event = "transport_repair",
            streamGeneration = snapshot.streamGeneration,
            trigger = "WATCHDOG",
            detail = "level=2"
        )
        return true
    }

    private fun observeSuccessfulTransportRepair() {
        if (!transportRepairAwaitingHealthyFrame) {
            return
        }

        val snapshot = CaptureStateStore.snapshot()
        if (
            snapshot.streamGeneration !=
                    lastTransportRepairStreamGeneration
        ) {
            transportRepairAwaitingHealthyFrame = false
            return
        }

        if (
            !CaptureService.isServiceAlive ||
            CaptureService.isCleanupInProgress ||
            snapshot.state != CaptureStateStore.STATE_RUNNING ||
            snapshot.frameAgeMs !in 0..STALE_RUNNING_FRAME_MS ||
            snapshot.encodedFrameCount <=
                    lastTransportRepairFrameCount
        ) {
            return
        }

        transportRepairAwaitingHealthyFrame = false
        val reset = CaptureRecoveryManager.resetAutomaticBudget()
        CaptureRecoveryDiagnostics.record(
            context = applicationContext,
            event = "transport_repair_recovered",
            streamGeneration = snapshot.streamGeneration,
            trigger = "WATCHDOG",
            firstFrame = true,
            detail = if (reset) {
                "level=2_budget_reset"
            } else {
                "level=2_budget_already_healthy"
            }
        )
    }

    private fun scheduleRecovery(
        reason: String,
        delayMs: Long,
        operationId: String = "",
        restart: Boolean = false,
        priority: Int,
        addJitter: Boolean = true,
        requestOrigin: CaptureRequestOrigin =
            CaptureRequestOrigin.AUTOMATIC
    ) {
        val explicit = priority >= PRIORITY_EXPLICIT
        val automaticDecision =
            if (explicit) {
                RecoveryAutomaticDecision(
                    allowed = true,
                    exhausted = false,
                    retryAfterMs = 0L
                )
            } else {
                CaptureRecoveryManager.automaticDecision()
            }
        if (!explicit && CaptureRecoveryManager.isActive()) {
            return
        }
        if (automaticDecision.exhausted) {
            if (operationId.isNotBlank()) {
                AgentOperationStore.fail(
                    operationId,
                    "automatic_recovery_budget_exhausted",
                    retryable = true
                )
            }
            return
        }

        val jitter = if (addJitter) recoveryJitterMs() else 0L
        val totalDelay =
            maxOf(
                delayMs.coerceAtLeast(0L) + jitter,
                automaticDecision.retryAfterMs
            )
        val dueAt = SystemClock.elapsedRealtime() + totalDelay
        val token: Long
        val pauseGeneration =
            AutoCapturePauseStore.mutationGeneration()

        synchronized(scheduleLock) {
            val currentActive = pendingRecoveryJob?.isActive == true
            val currentIsBetter =
                CaptureRequestSourcePolicy
                    .shouldKeepPendingRecovery(
                        pendingPriority =
                            pendingRecoveryPriority,
                        incomingPriority = priority,
                        pendingDueAtElapsedMs =
                            pendingRecoveryDueAtElapsedMs,
                        incomingDueAtElapsedMs = dueAt,
                        pendingOperationId =
                            pendingRecoveryOperationId,
                        incomingOperationId = operationId,
                        incomingExplicit = explicit
                    )
            val keepCurrent = currentActive && currentIsBetter

            if (keepCurrent) {
                if (operationId.isNotBlank()) {
                    AgentOperationStore.fail(
                        operationId,
                        "higher_priority_recovery_already_scheduled",
                        retryable = true
                    )
                }
                return
            }

            val supersededOperationId = pendingRecoveryOperationId
            if (currentActive &&
                supersededOperationId.isNotBlank() &&
                supersededOperationId != operationId
            ) {
                AgentOperationStore.cancel(
                    supersededOperationId,
                    "capture_request_superseded"
                )
            }

            pendingRecoveryJob?.cancel()
            pendingRecoveryToken += 1L
            token = pendingRecoveryToken
            pendingRecoveryDueAtElapsedMs = dueAt
            pendingRecoveryPriority = priority
            pendingRecoveryOperationId = operationId

            pendingRecoveryJob = scope.launch {
                delay(totalDelay)

                synchronized(scheduleLock) {
                    if (token != pendingRecoveryToken) {
                        return@launch
                    }
                    pendingRecoveryJob = null
                    pendingRecoveryDueAtElapsedMs = Long.MAX_VALUE
                    pendingRecoveryPriority = Int.MIN_VALUE
                    pendingRecoveryOperationId = ""
                }

                recoveryMutex.withLock {
                    performCaptureRecovery(
                        reason = reason,
                        requestedOperationId = operationId,
                        restart = restart,
                        explicit = explicit,
                        requestOrigin = requestOrigin,
                        expectedPauseGeneration = pauseGeneration
                    )
                }
            }
        }

        Log.i(
            TAG,
            "Recovery scheduled. reason=$reason " +
                    "origin=${requestOrigin.wireValue} " +
                    "delay=${totalDelay}ms restart=$restart " +
                    "priority=$priority " +
                    "pauseGeneration=$pauseGeneration"
        )
    }

    private suspend fun performCaptureRecovery(
        reason: String,
        requestedOperationId: String,
        restart: Boolean,
        explicit: Boolean,
        requestOrigin: CaptureRequestOrigin,
        expectedPauseGeneration: Long
    ) {
        KeepAliveController.acquire(applicationContext)

        val explicitlyStopped =
            isCaptureExplicitlyStopped()
        if (
            !AutoCapturePauseStore.isMutationCurrent(
                expectedPauseGeneration
            ) ||
            explicitlyStopped
        ) {
            if (requestedOperationId.isNotBlank()) {
                AgentOperationStore.cancel(
                    requestedOperationId,
                    "explicit_capture_stop"
                )
            }
            if (explicitlyStopped) {
                CaptureStateStore.markStopped()
            }
            return
        }

        if (AutoCapturePauseStore.isPaused(applicationContext) && !explicit) {
            scheduleAfterPauseIfFinite("PAUSED_$reason")
            return
        }

        if (
            deferRecoveryForStoryWingLaunch(
                reason = reason,
                requestedOperationId = requestedOperationId,
                restart = restart,
                explicit = explicit,
                requestOrigin = requestOrigin,
                phase = "entry"
            )
        ) {
            return
        }

        val power = currentPowerState()
        if (!power.first || power.second) {
            if (requestedOperationId.isNotBlank()) {
                AgentOperationStore.fail(
                    requestedOperationId,
                    if (!power.first) "device_not_interactive" else "device_idle",
                    retryable = true
                )
            }
            return
        }

        var operationId = requestedOperationId
        val snapshot = CaptureStateStore.snapshot()

        if (!restart && isCaptureHealthy()) {
            if (operationId.isNotBlank()) {
                AgentOperationStore.complete(
                    operationId,
                    "capture_already_running"
                )
            }
            return
        }

        if (!explicit) {
            val sinceLastRecovery =
                SystemClock.elapsedRealtime() - lastRecoveryAtElapsedMs
            if (sinceLastRecovery in 0 until RECOVERY_COOLDOWN_MS) {
                return
            }
        }

        if (
            snapshot.state == CaptureStateStore.STATE_WAITING_PERMISSION &&
            snapshot.stateDurationMs >= WAITING_PERMISSION_TIMEOUT_MS
        ) {
            AgentOperationStore.failPendingCapture(
                "waiting_permission_timeout",
                retryable = true
            )
        }

        if (
            snapshot.state == CaptureStateStore.STATE_STARTING &&
            snapshot.stateDurationMs >= STARTING_TIMEOUT_MS
        ) {
            AgentOperationStore.failPendingCapture(
                "capture_starting_timeout",
                retryable = true
            )
        }

        lastRecoveryAtElapsedMs = SystemClock.elapsedRealtime()

        if (operationId.isBlank()) {
            operationId = AgentOperationStore.begin(
                type = if (restart) {
                    AgentOperationStore.TYPE_CAPTURE_RESTART
                } else {
                    AgentOperationStore.TYPE_CAPTURE_START
                },
                reason = reason
            )
        }

        val beginResult = CaptureRecoveryManager.begin(
            operationId = operationId,
            trigger = reason,
            explicit = explicit,
            requestOrigin = requestOrigin
        )
        val recoverySession = beginResult.session
        if (recoverySession == null) {
            val message =
                if (beginResult.automaticDecision.exhausted) {
                    "automatic_recovery_budget_exhausted"
                } else {
                    "capture_recovery_already_active"
                }
            AgentOperationStore.fail(operationId, message, retryable = true)
            return
        }

        beginResult.supersededSession?.let { superseded ->
            AgentOperationStore.cancel(
                superseded.operationId,
                "capture_recovery_superseded"
            )
            CapturePermissionActivity.finishCurrentForRecoverySupersede(
                superseded.operationId
            )
            delay(250L)
        }

        if (!isRecoveryPauseGenerationCurrent(
                expectedPauseGeneration,
                operationId,
                recoverySession
            )
        ) {
            return
        }

        CaptureRecoveryDiagnostics.record(
            context = applicationContext,
            event = "started",
            operationId = operationId,
            recoveryGeneration = recoverySession.recoveryGeneration,
            streamGeneration = snapshot.streamGeneration,
            trigger = reason,
            explicit = explicit,
            requestOrigin = requestOrigin.wireValue,
            detail = if (restart) "level=3_restart" else "level=3_recover"
        )

        if (AutoCapturePauseStore.isPaused(applicationContext) && !explicit) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoverySession.recoveryGeneration
            )
            AgentOperationStore.cancel(
                operationId,
                "auto_capture_paused_during_recovery"
            )
            scheduleAfterPauseIfFinite("PAUSED_DURING_$reason")
            return
        }

        /*
         * recovery 작업이 대기하는 동안 StoryWing launch가 새로 시작됐을 수 있습니다.
         * CaptureService 정리나 권한 Activity 실행 직전에 다시 확인합니다.
         */
        if (
            deferRecoveryForStoryWingLaunch(
                reason = reason,
                requestedOperationId = operationId,
                restart = restart,
                explicit = explicit,
                requestOrigin = requestOrigin,
                phase = "before_capture_cleanup"
            )
        ) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoverySession.recoveryGeneration
            )
            return
        }

        if (isCaptureExplicitlyStopped()) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoverySession.recoveryGeneration
            )
            AgentOperationStore.cancel(
                operationId,
                "explicit_capture_stop_during_recovery"
            )
            CaptureStateStore.markStopped()
            return
        }

        if (
            CaptureRequestSourcePolicy
                .shouldStopCaptureBeforeStart(
                    serviceAlive =
                        CaptureService.isServiceAlive,
                    cleanupInProgress =
                        CaptureService.isCleanupInProgress,
                    captureState = snapshot.state
                )
        ) {
            CaptureStateStore.markFrozen("recovery:$reason")
            CaptureService.stop(applicationContext)

            val stopped = CaptureService.awaitFullyStopped(8_000L)
            if (!stopped) {
                val message = "capture_cleanup_timeout"
                CaptureStateStore.setError(message)
                failRecovery(
                    session = recoverySession,
                    message = message,
                    detail = "cleanup"
                )
                updateNotification("송출 정리 시간 초과", highPriority = true)
                return
            }
        }

        if (!isRecoveryPauseGenerationCurrent(
                expectedPauseGeneration,
                operationId,
                recoverySession
            )
        ) {
            if (isCaptureExplicitlyStopped()) {
                CaptureStateStore.markStopped()
            }
            return
        }

        val powerAfterStop = currentPowerState()
        if (!powerAfterStop.first || powerAfterStop.second) {
            val message = if (!powerAfterStop.first) {
                "device_not_interactive_after_cleanup"
            } else {
                "device_idle_after_cleanup"
            }
            CaptureStateStore.setError(message)
            failRecovery(
                session = recoverySession,
                message = message,
                detail = "power"
            )
            return
        }

        if (AutoCapturePauseStore.isPaused(applicationContext) && !explicit) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoverySession.recoveryGeneration
            )
            AgentOperationStore.cancel(
                operationId,
                "auto_capture_paused_after_cleanup"
            )
            CaptureStateStore.markStopped()
            scheduleAfterPauseIfFinite("PAUSED_AFTER_CLEANUP_$reason")
            return
        }

        if (
            deferRecoveryForStoryWingLaunch(
                reason = reason,
                requestedOperationId = operationId,
                restart = restart,
                explicit = explicit,
                requestOrigin = requestOrigin,
                phase = "before_permission_activity"
            )
        ) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoverySession.recoveryGeneration
            )
            return
        }

        CaptureStateStore.clearToIdle(clearOperation = false)
        CaptureStateStore.activeOperationId = operationId
        AgentOperationStore.markDispatched(
            operationId,
            "opening CapturePermissionActivity"
        )

        val opened = openCapturePermissionActivity(
            reason = reason,
            operationId = operationId,
            recoveryGeneration = recoverySession.recoveryGeneration,
            explicit = explicit,
            requestOrigin = requestOrigin,
            expectedPauseGeneration = expectedPauseGeneration
        )

        if (!opened) {
            if (
                !AutoCapturePauseStore.isMutationCurrent(
                    expectedPauseGeneration
                ) ||
                isCaptureExplicitlyStopped()
            ) {
                CaptureRecoveryManager.cancel(
                    operationId,
                    recoverySession.recoveryGeneration
                )
                AgentOperationStore.cancel(
                    operationId,
                    "capture_pause_changed_before_activity_launch"
                )
                if (isCaptureExplicitlyStopped()) {
                    CaptureStateStore.markStopped()
                }
                return
            }

            val message = "capture_permission_activity_start_failed"
            CaptureStateStore.setError(message)
            failRecovery(
                session = recoverySession,
                message = message,
                detail = "permission_activity"
            )
            updateNotification("화면공유 권한 화면 실행 실패", highPriority = true)
            return
        }

        CaptureRecoveryDiagnostics.record(
            context = applicationContext,
            event = "permission_dispatched",
            operationId = operationId,
            recoveryGeneration = recoverySession.recoveryGeneration,
            streamGeneration = CaptureStateStore.streamGeneration,
            trigger = reason,
            explicit = explicit,
            requestOrigin = requestOrigin.wireValue
        )

        verifyCaptureActivityLaunch(recoverySession)
    }

    private fun isRecoveryPauseGenerationCurrent(
        expectedPauseGeneration: Long,
        operationId: String,
        session: RecoverySession
    ): Boolean {
        if (
            AutoCapturePauseStore.isMutationCurrent(
                expectedPauseGeneration
            ) &&
            !isCaptureExplicitlyStopped()
        ) {
            return true
        }
        CaptureRecoveryManager.cancel(
            operationId,
            session.recoveryGeneration
        )
        AgentOperationStore.cancel(
            operationId,
            "capture_pause_changed_during_recovery"
        )
        return false
    }

    private fun isCaptureExplicitlyStopped(): Boolean {
        return AutoCapturePauseStore.isExplicitlyStopped(
            applicationContext
        )
    }

    private fun failRecovery(
        session: RecoverySession,
        message: String,
        detail: String,
        retryable: Boolean = true
    ) {
        if (
            !CaptureRecoveryManager.isCurrent(
                session.operationId,
                session.recoveryGeneration
            )
        ) {
            return
        }

        AgentOperationStore.fail(
            session.operationId,
            message,
            retryable = retryable
        )
        val failure = CaptureRecoveryManager.fail(
            session.operationId,
            session.recoveryGeneration
        )
        CaptureRecoveryDiagnostics.record(
            context = applicationContext,
            event = "failed",
            operationId = session.operationId,
            recoveryGeneration = session.recoveryGeneration,
            trigger = session.trigger,
            explicit = session.explicit,
            requestOrigin =
                session.requestOrigin.wireValue,
            failure = message,
            retryAfterMs = failure?.retryAfterMs ?: 0L,
            elapsedMs = (
                    SystemClock.elapsedRealtime() -
                            session.startedAtElapsedMs
                    ).coerceAtLeast(0L),
            detail = detail
        )
    }

    /**
     * StoryWing/OpenXR 앱 첫 프레임 보호 중에는 자동/수동/명시적 요청을 가리지 않고
     * CapturePermissionActivity 실행을 연기합니다.
     *
     * explicit 요청까지 통과시키던 기존 코드는 투명 MediaProjection Activity가
     * XR 앱 위로 올라와 오디오는 재생되지만 화면은 Meta 로딩 공간에 남는
     * 포커스 경쟁을 만들 수 있었습니다.
     */
    private fun deferRecoveryForStoryWingLaunch(
        reason: String,
        requestedOperationId: String,
        restart: Boolean,
        explicit: Boolean,
        requestOrigin: CaptureRequestOrigin,
        phase: String
    ): Boolean {
        if (!AppLaunchGuard.isActive()) {
            return false
        }

        val delayMs =
            AppLaunchGuard.remainingMs() +
                    APP_LAUNCH_GUARD_RECHECK_PADDING_MS

        /*
         * guard 만료 뒤 재예약된 복구가 RECOVERY_COOLDOWN_MS에 막히지 않게 합니다.
         */
        lastRecoveryAtElapsedMs = 0L

        Log.i(
            TAG,
            "Capture recovery deferred by StoryWing launch guard. " +
                    "phase=$phase reason=$reason " +
                    "package=${AppLaunchGuard.packageName()} " +
                    "delayMs=$delayMs explicit=$explicit restart=$restart " +
                    "operationId=$requestedOperationId"
        )

        scheduleRecovery(
            reason = "APP_LAUNCH_GUARD_$reason",
            delayMs = delayMs,
            operationId = requestedOperationId,
            restart = restart,
            priority = if (explicit) {
                PRIORITY_EXPLICIT
            } else {
                PRIORITY_AUTO
            },
            addJitter = false,
            requestOrigin = requestOrigin
        )

        return true
    }

    private fun verifyCaptureActivityLaunch(session: RecoverySession) {
        scope.launch {
            delay(ACTIVITY_LAUNCH_VERIFY_MS)
            if (isCaptureExplicitlyStopped()) {
                CaptureRecoveryManager.cancel(
                    session.operationId,
                    session.recoveryGeneration
                )
                AgentOperationStore.cancel(
                    session.operationId,
                    "explicit_capture_stop_during_permission"
                )
                CaptureStateStore.markStopped()
                return@launch
            }

            val operationId = session.operationId
            val state = AgentOperationStore.stateOf(operationId)
            val capture = CaptureStateStore.snapshot()

            val activityFlowStarted =
                state == AgentOperationStore.STATE_WAITING_PERMISSION ||
                        state == AgentOperationStore.STATE_STARTING ||
                        state == AgentOperationStore.STATE_COMPLETED ||
                        capture.state == CaptureStateStore.STATE_WAITING_PERMISSION ||
                        capture.state == CaptureStateStore.STATE_STARTING ||
                        capture.state == CaptureStateStore.STATE_RUNNING

            if (
                !activityFlowStarted &&
                AgentOperationStore.isPending(operationId) &&
                CaptureRecoveryManager.isCurrent(
                    operationId,
                    session.recoveryGeneration
                )
            ) {
                val message = "background_activity_start_blocked"
                CaptureStateStore.setError(message)
                failRecovery(
                    session = session,
                    message = message,
                    detail = "activity_launch_verify",
                    retryable = false
                )
                updateNotification(
                    "권한 화면이 차단되었습니다. Agent를 한 번 열어 주십시오.",
                    highPriority = true
                )
            }
        }
    }

    private fun openCapturePermissionActivity(
        reason: String,
        operationId: String,
        recoveryGeneration: Long,
        explicit: Boolean,
        requestOrigin: CaptureRequestOrigin,
        expectedPauseGeneration: Long
    ): Boolean {
        if (AppLaunchGuard.isActive()) {
            Log.w(
                TAG,
                "CapturePermissionActivity launch blocked by late StoryWing guard. " +
                        "package=${AppLaunchGuard.packageName()} " +
                        "reason=$reason operationId=$operationId"
            )
            return false
        }

        if (
            isCaptureExplicitlyStopped() ||
            !AutoCapturePauseStore.isMutationCurrent(
                expectedPauseGeneration
            )
        ) {
            Log.i(
                TAG,
                "CapturePermissionActivity launch blocked by stop race. " +
                        "origin=${requestOrigin.wireValue} " +
                        "reason=$reason operationId=$operationId"
            )
            return false
        }

        val intent = CapturePermissionActivity.createIntent(
            context = this,
            reason = reason,
            operationId = operationId,
            recoveryGeneration = recoveryGeneration,
            explicit = explicit,
            requestOrigin = requestOrigin,
            pauseGeneration = expectedPauseGeneration
        )

        return try {
            Log.w(
                TAG,
                "CapturePermissionActivity open. " +
                        "origin=${requestOrigin.wireValue} " +
                        "reason=$reason operationId=$operationId"
            )
            AutoCapturePauseStore.runIfMutationCurrent(
                expectedPauseGeneration
            ) {
                startActivity(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "CapturePermissionActivity open failed", e)
            false
        }
    }

    private fun scheduleAfterPauseIfFinite(reason: String) {
        val remaining = AutoCapturePauseStore.remainingMs(applicationContext)
        if (remaining <= 0L || remaining == Long.MAX_VALUE) return

        scheduleRecovery(
            reason = reason,
            delayMs = remaining + 500L,
            priority = PRIORITY_AUTO,
            addJitter = false
        )
    }

    private fun cancelPendingRecovery(): String {
        val pendingOperationId: String
        synchronized(scheduleLock) {
            pendingRecoveryToken += 1L
            pendingRecoveryJob?.cancel()
            pendingRecoveryJob = null
            pendingRecoveryDueAtElapsedMs = Long.MAX_VALUE
            pendingRecoveryPriority = Int.MIN_VALUE
            pendingOperationId =
                pendingRecoveryOperationId
            pendingRecoveryOperationId = ""
        }
        return pendingOperationId
    }

    private fun currentPowerState(): Pair<Boolean, Boolean> {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val idle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    pm.isDeviceIdleMode
            pm.isInteractive to idle
        } catch (_: Exception) {
            false to false
        }
    }

    private fun recoveryJitterMs(): Long {
        return try {
            val id = StableDeviceId.get(applicationContext)
            val positiveHash = id.hashCode().toLong() and 0x7FFF_FFFFL
            positiveHash % 2_500L
        } catch (_: Exception) {
            0L
        }
    }

    private fun startAsForeground(text: String) {
        val notification = buildNotification(text, highPriority = false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(
        text: String,
        highPriority: Boolean
    ) {
        try {
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(text, highPriority)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Notification update failed", e)
        }
    }

    private fun buildNotification(
        text: String,
        highPriority: Boolean
    ): android.app.Notification {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        val pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else {
                    0
                }

        val pendingIntent = PendingIntent.getActivity(
            this,
            24001,
            mainIntent,
            pendingIntentFlags
        )

        return NotificationCompat.Builder(
            this,
            if (highPriority) RECOVERY_CHANNEL_ID else CHANNEL_ID
        )
            .setContentTitle("MultiQuest")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(
                if (highPriority) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_LOW
                }
            )
            .build()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Agent Service",
                NotificationManager.IMPORTANCE_LOW
            )
        )

        manager.createNotificationChannel(
            NotificationChannel(
                RECOVERY_CHANNEL_ID,
                "Recovery",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    private fun acquireMulticastLock() {
        try {
            val wifi =
                applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

            multicastLock = wifi.createMulticastLock(
                "MultiQuest:MulticastLock"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }

            Log.i(TAG, "Multicast lock acquired")
        } catch (e: Exception) {
            Log.e(TAG, "Multicast lock acquire failed", e)
        }
    }

    private fun registerNetworkCallback() {
        connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val sessionChanged =
                    networkSessionTracker.onAvailable(network)
                if (sessionChanged) {
                    Log.i(
                        TAG,
                        "Wi-Fi network available. generation=" +
                            networkSessionTracker.currentGeneration()
                    )
                }

                val ipv4 =
                    AgentStatus.currentIpv4(
                        applicationContext,
                        network
                    )
                if (ipv4 == null) {
                    if (!promoteUsableFallbackNetwork(network) &&
                        networkSessionTracker.isCurrent(network)
                    ) {
                        AgentManagementState.markNetworkUnavailable()
                    }
                    return
                }

                val networkChanged =
                    if (sessionChanged) {
                        AgentManagementState
                            .markNetworkSessionChanged(ipv4)
                    } else {
                        AgentManagementState
                            .markNetworkAvailable(ipv4)
                    }
                if (!networkChanged) {
                    return
                }

                mainHandler.post {
                    requestHttpServerStart("NETWORK_AVAILABLE")
                    scheduleNsdReregister()
                }

                if (!isCaptureHealthy() &&
                    !AutoCapturePauseStore.isPaused(
                        applicationContext
                    )
                ) {
                    scheduleRecovery(
                        reason = "NETWORK_AVAILABLE",
                        delayMs = NETWORK_AVAILABLE_CHECK_DELAY_MS,
                        priority = PRIORITY_EVENT
                    )
                }
            }

            override fun onLost(network: Network) {
                if (!networkSessionTracker.onLost(network)) {
                    Log.d(TAG, "Ignore stale Wi-Fi network lost")
                    return
                }

                val disposition =
                    AgentNetworkLossPolicy.afterActiveNetworkLost(
                        hasRemainingNetwork =
                            networkSessionTracker.hasCurrentNetwork(),
                        usableFallbackPromoted =
                            promoteUsableFallbackNetwork(network)
                    )
                if (
                    disposition ==
                    AgentNetworkLossDisposition.USABLE_FALLBACK
                ) {
                    return
                }

                AgentManagementState.markNetworkUnavailable(
                    disconnectConfirmed =
                        disposition ==
                            AgentNetworkLossDisposition
                                .CONFIRMED_DISCONNECT
                )
                unregisterNsdIfStillUnavailable()
                if (
                    disposition ==
                    AgentNetworkLossDisposition.CONFIRMED_DISCONNECT
                ) {
                    Log.w(TAG, "Active Wi-Fi network lost")
                } else {
                    Log.i(
                        TAG,
                        "Active Wi-Fi network lost; fallback is awaiting IPv4"
                    )
                }
            }

            override fun onUnavailable() {
                networkSessionTracker.onUnavailable()
                AgentManagementState.markNetworkUnavailable(
                    disconnectConfirmed = true
                )
                unregisterNsdIfStillUnavailable()
                Log.w(TAG, "Wi-Fi network unavailable")
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties
            ) {
                val ipv4 =
                    AgentStatus.currentIpv4(
                        applicationContext,
                        network
                    )
                if (ipv4 == null) {
                    if (
                        networkSessionTracker.isCurrent(network) &&
                        !promoteUsableFallbackNetwork(network)
                    ) {
                        AgentManagementState
                            .markNetworkUnavailable()
                        unregisterNsdIfStillUnavailable()
                    }
                    return
                }

                if (!networkSessionTracker.isCurrent(network)) {
                    val currentIpv4 =
                        networkSessionTracker
                            .currentNetwork()
                            ?.let {
                                AgentStatus.currentIpv4(
                                    applicationContext,
                                    it
                                )
                            }
                    if (currentIpv4 != null) {
                        return
                    }
                    if (!networkSessionTracker.promote(network)) {
                        if (!promoteUsableFallbackNetwork(network)) {
                            AgentManagementState
                                .markNetworkUnavailable()
                        }
                        return
                    }
                    AgentManagementState
                        .markNetworkSessionChanged(ipv4)
                    mainHandler.post {
                        requestHttpServerStart(
                            "NETWORK_LINK_FALLBACK"
                        )
                        scheduleNsdReregister()
                    }
                    return
                }

                if (!AgentManagementState
                        .markNetworkAvailable(ipv4)
                ) {
                    return
                }
                mainHandler.post {
                    requestHttpServerStart("NETWORK_LINK_CHANGED")
                    scheduleNsdReregister()
                }
            }
        }

        networkCallback = callback

        try {
            connectivityManager?.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.e(TAG, "Network callback register failed", e)
        }
    }

    private fun promoteUsableFallbackNetwork(
        rejectedNetwork: Network
    ): Boolean {
        val fallback =
            networkSessionTracker.availableNetworks()
                .asReversed()
                .firstOrNull { candidate ->
                    candidate != rejectedNetwork &&
                        AgentStatus.currentIpv4(
                            applicationContext,
                            candidate
                        ) != null
                } ?: return false
        val ipv4 =
            AgentStatus.currentIpv4(
                applicationContext,
                fallback
            ) ?: return false
        if (
            networkSessionTracker.currentNetwork() != fallback &&
            !networkSessionTracker.promote(fallback)
        ) {
            return false
        }
        AgentManagementState.markNetworkSessionChanged(ipv4)
        Log.i(
            TAG,
            "Promoted usable Wi-Fi fallback. ipv4=$ipv4"
        )
        mainHandler.post {
            requestHttpServerStart("NETWORK_FALLBACK")
            scheduleNsdReregister()
        }
        return true
    }

    private fun unregisterNsdIfStillUnavailable() {
        mainHandler.post {
            if (AgentManagementState.snapshot().networkAvailable) {
                return@post
            }

            cancelPendingNsdReregister()
            if (::nsdAdvertiser.isInitialized) {
                nsdAdvertiser.unregister()
            }
        }
    }

    /**
     * Wi-Fi 재연결 또는 IP 변경 뒤 NSD 광고를 안전하게 다시 등록합니다.
     *
     * AgentNsdAdvertiser의 상태 기계가 현재 콜백 완료를 확인한 뒤
     * 기존 광고를 해제하고 새 광고를 등록하도록 마지막 요청만 전달합니다.
     */
    private fun scheduleNsdReregister() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                scheduleNsdReregister()
            }
            return
        }

        cancelPendingNsdReregister()

        val management =
            AgentManagementState.snapshot()
        if (
            !::nsdAdvertiser.isInitialized ||
            statusPort <= 0 ||
            !networkSessionTracker.hasCurrentNetwork() ||
            management.httpState !=
                AgentManagementState.HTTP_READY ||
            management.currentIpv4.isBlank()
        ) {
            return
        }
        val expectedGeneration =
            networkSessionTracker.currentGeneration()
        val expectedIpv4 =
            management.currentIpv4

        val runnable = Runnable {
            pendingNsdReregisterRunnable = null
            val latest =
                AgentManagementState.snapshot()

            if (
                !::nsdAdvertiser.isInitialized ||
                statusPort <= 0 ||
                !networkSessionTracker.hasCurrentNetwork() ||
                latest.httpState !=
                    AgentManagementState.HTTP_READY ||
                latest.currentIpv4 != expectedIpv4 ||
                networkSessionTracker.currentGeneration() !=
                    expectedGeneration
            ) {
                return@Runnable
            }

            try {
                nsdAdvertiser.register(
                    statusPort = statusPort,
                    rtspPort = RTSP_PORT
                )

                Log.i(
                    TAG,
                    "NSD re-registration requested. " +
                            "statusPort=$statusPort rtspPort=$RTSP_PORT"
                )
            } catch (e: Exception) {
                Log.e(TAG, "NSD re-register failed", e)
            }
        }

        pendingNsdReregisterRunnable = runnable
        mainHandler.postDelayed(runnable, 750L)
    }

    private fun cancelPendingNsdReregister() {
        pendingNsdReregisterRunnable?.let { runnable ->
            try {
                mainHandler.removeCallbacks(runnable)
            } catch (_: Exception) {
            }
        }

        pendingNsdReregisterRunnable = null
    }

    private fun registerPowerReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                powerReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(powerReceiver, filter)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cancelPendingRecovery()
        cancelPendingNsdReregister()
        synchronized(httpStartLock) {
            serviceActive = false
            tdg.oculuswirelessadb.capture.ClassroomDisplay.agentActive = false
            tdg.oculuswirelessadb.capture.ClassroomDisplay.end("agent_destroy")
            httpStartJob?.cancel()
            httpStartJob = null
            AgentManagementState.markHttpStopped()
        }
        AgentManagementState.markNetworkUnavailable()

        try {
            if (::httpServer.isInitialized) httpServer.stop()
        } catch (e: Exception) {
            Log.e(TAG, "HTTP server stop failed", e)
        }

        try {
            if (::nsdAdvertiser.isInitialized) nsdAdvertiser.unregister()
        } catch (e: Exception) {
            Log.e(TAG, "NSD unregister failed", e)
        }

        try {
            networkCallback?.let {
                connectivityManager?.unregisterNetworkCallback(it)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Network callback unregister failed", e)
        }
        networkCallback = null

        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "MulticastLock release failed", e)
        }
        multicastLock = null

        try {
            unregisterReceiver(powerReceiver)
        } catch (_: Exception) {
        }

        try {
            mainHandler.removeCallbacksAndMessages(null)
        } catch (_: Exception) {
        }

        KeepAliveController.release()
        scope.cancel()
        super.onDestroy()
    }
}