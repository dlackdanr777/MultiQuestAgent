package tdg.oculuswirelessadb

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import tdg.oculuswirelessadb.agent.AgentOperationStore
import tdg.oculuswirelessadb.agent.AgentService
import tdg.oculuswirelessadb.agent.AgentUiState
import tdg.oculuswirelessadb.agent.AutoCapturePauseStore
import tdg.oculuswirelessadb.agent.AppLaunchGuard
import tdg.oculuswirelessadb.agent.CaptureRequestOrigin
import tdg.oculuswirelessadb.agent.CaptureRequestSourcePolicy
import tdg.oculuswirelessadb.agent.CaptureRecoveryDiagnostics
import tdg.oculuswirelessadb.agent.CaptureRecoveryManager
import tdg.oculuswirelessadb.agent.KeepAliveController
import tdg.oculuswirelessadb.capture.CaptureService
import tdg.oculuswirelessadb.capture.CaptureStateStore
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

class CapturePermissionActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CapturePermission"
        private const val REQUEST_CAPTURE = 1000

        private const val EXTRA_REASON = "captureReason"
        private const val EXTRA_OPERATION_ID = "captureOperationId"
        private const val EXTRA_RECOVERY_GENERATION = "captureRecoveryGeneration"
        private const val EXTRA_EXPLICIT = "captureExplicit"
        private const val EXTRA_REQUEST_ORIGIN = "captureRequestOrigin"
        private const val EXTRA_PAUSE_GENERATION = "capturePauseGeneration"

        private const val REQUEST_DELAY_MS = 250L
        private const val PERMISSION_RESULT_TIMEOUT_MS = 30_000L
        private const val WAIT_RUNNING_TIMEOUT_MS = 25_000L
        private const val WAIT_RUNNING_INTERVAL_MS = 250L
        private const val STALE_WAITING_PERMISSION_MS = 35_000L
        private const val STALE_STARTING_MS = 30_000L
        private const val DENIED_RETRY_PAUSE_MS = 2 * 60 * 1000L

        private var currentRef: WeakReference<CapturePermissionActivity>? = null
        private val companionHandler = Handler(Looper.getMainLooper())
        private val pendingRetryToken = AtomicLong(0L)

        @Volatile
        private var pendingRetryRunnable: Runnable? = null

        /** 앱 종료 명령과 동시에 떠 있는 MediaProjection 권한 UI를 닫습니다. */
        fun finishCurrentForUiDisable() {
            cancelPendingRetryLaunch("ui_disabled")
            val action = Runnable {
                currentRef
                    ?.get()
                    ?.finishForUiDisable()
            }

            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run()
            } else {
                companionHandler.post(action)
            }
        }

        /**
         * 외부 StoryWing 앱 실행 전에 이미 열려 있던 권한 Activity만 닫습니다.
         * launch 이후 반복 정리는 수행하지 않습니다.
         */
        fun finishCurrentForExternalLaunchNow() {
            cancelPendingRetryLaunch("external_launch")
            val action = Runnable {
                currentRef
                    ?.get()
                    ?.finishForExternalLaunch()
            }

            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run()
            } else {
                companionHandler.post(action)
            }
        }

        fun finishCurrentForExternalLaunch() {
            finishCurrentForExternalLaunchNow()
        }

        fun finishCurrentForRecoverySupersede(operationId: String) {
            cancelPendingRetryLaunch("recovery_superseded")
            val action = Runnable {
                currentRef
                    ?.get()
                    ?.finishForRecoverySupersede(operationId)
            }

            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run()
            } else {
                companionHandler.post(action)
            }
        }

        internal fun createIntent(
            context: Context,
            reason: String,
            operationId: String = "",
            recoveryGeneration: Long = 0L,
            explicit: Boolean = false,
            requestOrigin: CaptureRequestOrigin =
                CaptureRequestOrigin.AUTOMATIC,
            pauseGeneration: Long = 0L
        ): Intent {
            return Intent(context, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

                putExtra(EXTRA_REASON, reason)
                putExtra(EXTRA_OPERATION_ID, operationId)
                putExtra(EXTRA_RECOVERY_GENERATION, recoveryGeneration)
                putExtra(EXTRA_EXPLICIT, explicit)
                putExtra(
                    EXTRA_REQUEST_ORIGIN,
                    requestOrigin.wireValue
                )
                putExtra(EXTRA_PAUSE_GENERATION, pauseGeneration)
            }
        }

        private fun cancelPendingRetryLaunch(reason: String) {
            pendingRetryToken.incrementAndGet()
            pendingRetryRunnable?.let(
                companionHandler::removeCallbacks
            )
            pendingRetryRunnable = null
            Log.i(
                TAG,
                "Pending CapturePermissionActivity retry cancelled. reason=$reason"
            )
        }
    }

    private lateinit var projectionManager: MediaProjectionManager

    private val handler = Handler(Looper.getMainLooper())

    private var requested = false
    private var resultHandled = false
    private var finishingCaptureTask = false
    private var reason: String = ""
    private var operationId: String = ""
    private var recoveryGeneration: Long = 0L
    private var explicit: Boolean = false
    private var requestOrigin: CaptureRequestOrigin =
        CaptureRequestOrigin.AUTOMATIC
    private var pauseGeneration: Long = 0L
    private var flowStartedAtElapsedMs: Long = 0L

    private val permissionTimeoutRunnable = Runnable {
        if (!requested || resultHandled || finishingCaptureTask) {
            return@Runnable
        }

        val message = "media_projection_permission_timeout"
        Log.w(TAG, "$message. reason=$reason operationId=$operationId")

        requested = false
        resultHandled = true
        CaptureStateStore.setError(message)
        failRecovery(
            message = message,
            retryable = true,
            detail = "permission_timeout"
        )

        finishCaptureTaskCleanly()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        readIntentData(intent)
        flowStartedAtElapsedMs = SystemClock.elapsedRealtime()

        if (!isCaptureFlowCurrent()) {
            rejectCaptureFlow(
                "capture_activity_intent_stale"
            )
            finishCaptureTaskCleanly(
                cancelPendingRetry = false
            )
            return
        }

        Log.i(
            TAG,
            "Capture permission lifecycle. event=onCreate " +
                    "origin=${requestOrigin.wireValue} " +
                    "reason=$reason operationId=$operationId " +
                    "pauseGeneration=$pauseGeneration"
        )
        currentRef = WeakReference(this)
        AgentUiState.isCapturePermissionActivityAlive = true

        /*
         * StoryWing/OpenXR 앱 실행 보호 구간에는 투명 권한 Activity도
         * 전면 포커스를 가져가면 안 됩니다.
         */
        if (AppLaunchGuard.isActive()) {
            Log.i(
                TAG,
                "CapturePermissionActivity suppressed by launch guard. " +
                        "package=${AppLaunchGuard.packageName()} " +
                        "reason=$reason operationId=$operationId"
            )

            cancelOperationForExternalLaunch()
            finishForExternalLaunch()
            return
        }

        makeWindowTransparent()

        projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        AgentService.start(this)
        KeepAliveController.acquire(this)

        setContentView(
            TextView(this).apply {
                text = ""
                gravity = Gravity.CENTER
                setTextColor(Color.TRANSPARENT)
                setBackgroundColor(Color.TRANSPARENT)
            }
        )

        AgentOperationStore.markDispatched(
            operationId,
            "CapturePermissionActivity.onCreate"
        )

        if (!isScreenInteractive()) {
            failAndFinish(
                message = "device_not_interactive",
                retryable = true
            )
            return
        }

        handler.postDelayed(
            { requestCapturePermissionOnce() },
            REQUEST_DELAY_MS
        )
    }

    override fun onResume() {
        super.onResume()

        if (!isCaptureFlowCurrent()) {
            rejectCaptureFlow(
                "capture_activity_resumed_stale"
            )
            finishCaptureTaskCleanly(
                cancelPendingRetry = false
            )
            return
        }

        if (AppLaunchGuard.isActive()) {
            Log.i(
                TAG,
                "CapturePermissionActivity resume suppressed by launch guard. " +
                        "package=${AppLaunchGuard.packageName()} " +
                        "operationId=$operationId"
            )

            cancelOperationForExternalLaunch()
            finishForExternalLaunch()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return

        val incomingOperationId = intent
            .getStringExtra(EXTRA_OPERATION_ID)
            .orEmpty()
        val incomingReason = intent
            .getStringExtra(EXTRA_REASON)
            .orEmpty()
        val incomingRecoveryGeneration = intent.getLongExtra(
            EXTRA_RECOVERY_GENERATION,
            0L
        )
        val incomingExplicit = intent.getBooleanExtra(
            EXTRA_EXPLICIT,
            false
        )
        val incomingRequestOrigin =
            CaptureRequestOrigin.decode(
                intent.getStringExtra(EXTRA_REQUEST_ORIGIN)
            )
        val incomingPauseGeneration = intent.getLongExtra(
            EXTRA_PAUSE_GENERATION,
            0L
        )

        if (
            !isIncomingCaptureFlowCurrent(
                incomingRequestOrigin,
                incomingOperationId,
                incomingRecoveryGeneration,
                incomingPauseGeneration
            )
        ) {
            cancelCaptureRequest(
                operationId = incomingOperationId,
                recoveryGeneration =
                    incomingRecoveryGeneration,
                message = "capture_activity_intent_stale"
            )
            Log.i(
                TAG,
                "Stale CapturePermissionActivity new Intent rejected. " +
                        "origin=${incomingRequestOrigin.wireValue} " +
                        "operationId=$incomingOperationId"
            )
            return
        }

        if (AppLaunchGuard.isActive()) {
            Log.i(
                TAG,
                "CapturePermissionActivity new Intent suppressed by launch guard. " +
                        "package=${AppLaunchGuard.packageName()} " +
                        "incomingOperationId=$incomingOperationId"
            )

            if (
                incomingOperationId.isNotBlank() &&
                AgentOperationStore.isPending(incomingOperationId)
            ) {
                AgentOperationStore.cancel(
                    incomingOperationId,
                    "capture_ui_deferred_by_storywing_launch"
                )
            }

            cancelOperationForExternalLaunch()
            finishForExternalLaunch()
            return
        }

        if (
            !finishingCaptureTask &&
            (requested || resultHandled)
        ) {
            if (
                incomingOperationId.isNotBlank() &&
                incomingOperationId != operationId &&
                !CaptureRecoveryManager.isCurrent(
                    incomingOperationId,
                    incomingRecoveryGeneration
                )
            ) {
                AgentOperationStore.fail(
                    incomingOperationId,
                    "capture_permission_already_in_progress",
                    retryable = true
                )
            }

            Log.i(
                TAG,
                "Duplicate capture request ignored while consent is active. " +
                        "currentOperationId=$operationId incomingOperationId=$incomingOperationId"
            )

            if (
                CaptureRecoveryManager.isCurrent(
                    incomingOperationId,
                    incomingRecoveryGeneration
                )
            ) {
                val retryIntent = createIntent(
                    context = applicationContext,
                    reason = incomingReason,
                    operationId = incomingOperationId,
                    recoveryGeneration = incomingRecoveryGeneration,
                    explicit = incomingExplicit,
                    requestOrigin = incomingRequestOrigin,
                    pauseGeneration = incomingPauseGeneration
                )
                finishForRecoverySupersede(operationId)
                schedulePermissionRetry(
                    retryIntent = retryIntent,
                    operationId = incomingOperationId,
                    recoveryGeneration =
                        incomingRecoveryGeneration,
                    requestOrigin = incomingRequestOrigin,
                    pauseGeneration =
                        incomingPauseGeneration
                )
            }
            return
        }

        setIntent(intent)
        reason = incomingReason
        operationId = incomingOperationId
        recoveryGeneration = intent.getLongExtra(
            EXTRA_RECOVERY_GENERATION,
            0L
        )
        explicit = intent.getBooleanExtra(EXTRA_EXPLICIT, false)
        requestOrigin = incomingRequestOrigin
        pauseGeneration = intent.getLongExtra(
            EXTRA_PAUSE_GENERATION,
            0L
        )

        if (!resultHandled && !finishingCaptureTask) {
            handler.postDelayed(
                { requestCapturePermissionOnce() },
                REQUEST_DELAY_MS
            )
        }
    }

    private fun readIntentData(intent: Intent?) {
        reason = intent
            ?.getStringExtra(EXTRA_REASON)
            .orEmpty()

        operationId = intent
            ?.getStringExtra(EXTRA_OPERATION_ID)
            .orEmpty()
        recoveryGeneration = intent
            ?.getLongExtra(EXTRA_RECOVERY_GENERATION, 0L)
            ?: 0L
        explicit = intent
            ?.getBooleanExtra(EXTRA_EXPLICIT, false)
            ?: false
        requestOrigin = CaptureRequestOrigin.decode(
            intent?.getStringExtra(EXTRA_REQUEST_ORIGIN)
        )
        pauseGeneration = intent
            ?.getLongExtra(EXTRA_PAUSE_GENERATION, 0L)
            ?: 0L
    }

    private fun isCaptureFlowCurrent(): Boolean {
        return isIncomingCaptureFlowCurrent(
            requestOrigin,
            operationId,
            recoveryGeneration,
            pauseGeneration
        )
    }

    private fun isIncomingCaptureFlowCurrent(
        incomingRequestOrigin: CaptureRequestOrigin,
        incomingOperationId: String,
        incomingRecoveryGeneration: Long,
        incomingPauseGeneration: Long
    ): Boolean {
        return CaptureRequestSourcePolicy
            .canLaunchPermissionActivity(
                origin = incomingRequestOrigin,
                retryTicketCurrent = true,
                operationPending =
                    AgentOperationStore.isPending(
                        incomingOperationId
                    ),
                recoveryCurrent =
                    incomingRecoveryGeneration > 0L &&
                            CaptureRecoveryManager.isCurrent(
                                incomingOperationId,
                                incomingRecoveryGeneration
                            ),
                explicitlyStopped =
                    AutoCapturePauseStore
                        .isExplicitlyStopped(this),
                expectedPauseGeneration =
                    incomingPauseGeneration,
                currentPauseGeneration =
                    AutoCapturePauseStore
                        .mutationGeneration()
            )
    }

    private fun rejectCaptureFlow(message: String) {
        Log.i(
            TAG,
            "CapturePermissionActivity flow rejected. " +
                    "message=$message " +
                    "origin=${requestOrigin.wireValue} " +
                    "operationId=$operationId"
        )
        cancelCaptureRequest(
            operationId = operationId,
            recoveryGeneration = recoveryGeneration,
            message = message
        )
    }

    private fun cancelCaptureRequest(
        operationId: String,
        recoveryGeneration: Long,
        message: String
    ) {
        if (
            operationId.isNotBlank() &&
            AgentOperationStore.isPending(operationId)
        ) {
            AgentOperationStore.cancel(operationId, message)
        }
        if (recoveryGeneration > 0L) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoveryGeneration
            )
        }
    }

    private fun schedulePermissionRetry(
        retryIntent: Intent,
        operationId: String,
        recoveryGeneration: Long,
        requestOrigin: CaptureRequestOrigin,
        pauseGeneration: Long
    ) {
        cancelPendingRetryLaunch(
            "replace_pending_retry"
        )
        val token = pendingRetryToken.incrementAndGet()
        lateinit var runnable: Runnable
        runnable = Runnable {
            if (token != pendingRetryToken.get()) {
                return@Runnable
            }
            if (pendingRetryRunnable === runnable) {
                pendingRetryRunnable = null
            }

            val launchAllowed =
                CaptureRequestSourcePolicy
                    .canLaunchPermissionActivity(
                        origin = requestOrigin,
                        retryTicketCurrent = true,
                        operationPending =
                            AgentOperationStore.isPending(
                                operationId
                            ),
                        recoveryCurrent =
                            CaptureRecoveryManager.isCurrent(
                                operationId,
                                recoveryGeneration
                            ),
                        explicitlyStopped =
                            AutoCapturePauseStore
                                .isExplicitlyStopped(
                                    applicationContext
                                ),
                        expectedPauseGeneration =
                            pauseGeneration,
                        currentPauseGeneration =
                            AutoCapturePauseStore
                                .mutationGeneration()
                    )

            if (!launchAllowed) {
                cancelCaptureRequest(
                    operationId = operationId,
                    recoveryGeneration =
                        recoveryGeneration,
                    message =
                        "pending_capture_activity_retry_stale"
                )
                Log.i(
                    TAG,
                    "Pending CapturePermissionActivity retry ignored. " +
                            "origin=${requestOrigin.wireValue} " +
                            "operationId=$operationId"
                )
                return@Runnable
            }

            try {
                val launched =
                    AutoCapturePauseStore
                        .runIfMutationCurrent(
                            pauseGeneration
                        ) {
                            applicationContext
                                .startActivity(retryIntent)
                        }

                if (!launched) {
                    cancelCaptureRequest(
                        operationId = operationId,
                        recoveryGeneration =
                            recoveryGeneration,
                        message =
                            "capture_pause_changed_before_activity_launch"
                    )
                }
            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "Pending CapturePermissionActivity retry failed. " +
                            "origin=${requestOrigin.wireValue} " +
                            "operationId=$operationId",
                    e
                )
                AgentOperationStore.fail(
                    operationId,
                    e.message
                        ?: "capture_activity_retry_failed",
                    retryable = true
                )
                CaptureRecoveryManager.fail(
                    operationId,
                    recoveryGeneration
                )
            }
        }

        pendingRetryRunnable = runnable
        companionHandler.postDelayed(runnable, REQUEST_DELAY_MS)
    }

    private fun isScreenInteractive(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isInteractive && !(
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                            pm.isDeviceIdleMode
                    )
        } catch (_: Exception) {
            false
        }
    }

    private fun makeWindowTransparent() {
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setDimAmount(0.0f)

        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)

        if (
            isScreenInteractive() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
        ) {
            try {
                setShowWhenLocked(true)
                setTurnScreenOn(true)

                val keyguardManager =
                    getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

                keyguardManager.requestDismissKeyguard(this, null)
            } catch (e: Exception) {
                Log.w(TAG, "잠금 화면 설정 실패", e)
            }
        }

        try {
            overridePendingTransition(0, 0)
        } catch (_: Exception) {
        }
    }

    private fun requestCapturePermissionOnce() {
        if (requested || resultHandled || finishingCaptureTask) return

        if (!isCaptureFlowCurrent()) {
            rejectCaptureFlow(
                "capture_permission_request_stale"
            )
            finishCaptureTaskCleanly(
                cancelPendingRetry = false
            )
            return
        }

        if (AppLaunchGuard.isActive()) {
            Log.i(
                TAG,
                "Capture permission request deferred by StoryWing launch. " +
                        "package=${AppLaunchGuard.packageName()} " +
                        "remainingMs=${AppLaunchGuard.remainingMs()} " +
                        "operationId=$operationId"
            )

            cancelOperationForExternalLaunch()
            finishForExternalLaunch()
            return
        }

        if (!isScreenInteractive()) {
            failAndFinish("device_not_interactive", retryable = true)
            return
        }

        val snapshot = CaptureStateStore.snapshot()

        if (
            snapshot.state == CaptureStateStore.STATE_RUNNING &&
            snapshot.encodedFrameCount > 0L &&
            snapshot.frameAgeMs in 0..5_000L
        ) {
            if (recoveryGeneration > 0L) {
                failRecovery(
                    message = "unexpected_healthy_session_before_restart",
                    retryable = true,
                    detail = "generation_mismatch"
                )
            } else {
                AgentOperationStore.complete(
                    operationId,
                    "capture_already_running"
                )
                CaptureRecoveryManager.completeFirstFrame()
            }
            finishCaptureTaskCleanly()
            return
        }

        if (
            snapshot.state == CaptureStateStore.STATE_WAITING_PERMISSION &&
            snapshot.stateDurationMs < STALE_WAITING_PERMISSION_MS
        ) {
            failOperationOnlyAndFinish(
                message = "another_permission_request_is_active",
                retryable = true
            )
            return
        }

        if (
            snapshot.state == CaptureStateStore.STATE_STARTING &&
            snapshot.stateDurationMs < STALE_STARTING_MS
        ) {
            failOperationOnlyAndFinish(
                message = "another_capture_start_is_active",
                retryable = true
            )
            return
        }

        if (
            snapshot.state == CaptureStateStore.STATE_WAITING_PERMISSION ||
            snapshot.state == CaptureStateStore.STATE_STARTING
        ) {
            CaptureStateStore.setError("stale_capture_start_state")
            CaptureService.stop(this)
        }

        try {
            requested = true
            CaptureStateStore.markWaitingPermission(operationId)
            AgentOperationStore.markWaitingPermission(
                operationId,
                "MediaProjection consent UI opened"
            )

            val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
                projectionManager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                projectionManager.createScreenCaptureIntent()
            }

            Log.i(
                TAG,
                "화면공유 권한 요청 실행. reason=$reason operationId=$operationId"
            )

            handler.postDelayed(
                permissionTimeoutRunnable,
                PERMISSION_RESULT_TIMEOUT_MS
            )

            val launched =
                AutoCapturePauseStore.runIfMutationCurrent(
                    pauseGeneration
                ) {
                    startActivityForResult(
                        captureIntent,
                        REQUEST_CAPTURE
                    )
                }

            if (!launched) {
                requested = false
                handler.removeCallbacks(
                    permissionTimeoutRunnable
                )
                rejectCaptureFlow(
                    "capture_pause_changed_before_permission_ui"
                )
                finishCaptureTaskCleanly(
                    cancelPendingRetry = false
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "화면공유 권한 요청 실패. reason=$reason", e)
            failAndFinishAccordingToSource(
                message = e.message ?: "permission_activity_start_failed",
                retryable = true
            )
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode != REQUEST_CAPTURE) return
        if (resultHandled || finishingCaptureTask) return

        if (!isCaptureFlowCurrent()) {
            rejectCaptureFlow(
                "capture_permission_result_stale"
            )
            finishCaptureTaskCleanly(
                cancelPendingRetry = false
            )
            return
        }

        if (AppLaunchGuard.isActive()) {
            Log.w(
                TAG,
                "Late MediaProjection result ignored during external app session. " +
                        "package=${AppLaunchGuard.packageName()} operationId=$operationId"
            )
            cancelOperationForExternalLaunch()
            finishForExternalLaunch()
            return
        }

        handler.removeCallbacks(permissionTimeoutRunnable)
        resultHandled = true
        requested = false

        if (resultCode == RESULT_OK && data != null) {
            Log.i(
                TAG,
                "화면공유 권한 획득 성공. reason=$reason operationId=$operationId"
            )

            CaptureStateStore.activeOperationId = operationId
            AgentOperationStore.markStarting(
                operationId,
                "MediaProjection consent granted"
            )

            CaptureService.start(
                context = this,
                resultCode = resultCode,
                data = data,
                operationId = operationId,
                reason = reason,
                recoveryGeneration = recoveryGeneration,
                expectedPauseGeneration = pauseGeneration
            )

            waitUntilCaptureRunningThenFinish(
                startedAtElapsedMs = SystemClock.elapsedRealtime()
            )
        } else {
            Log.w(
                TAG,
                "화면공유 권한 거부됨. reason=$reason operationId=$operationId"
            )

            AutoCapturePauseStore.pause(
                context = this,
                durationMs = DENIED_RETRY_PAUSE_MS,
                reason = "MEDIA_PROJECTION_DENIED"
            )
            pauseGeneration =
                AutoCapturePauseStore.mutationGeneration()

            CaptureStateStore.setError("media_projection_permission_denied")
            failRecovery(
                message = "media_projection_permission_denied",
                retryable = true,
                detail = "permission_denied"
            )

            finishAccordingToSource()
        }
    }

    private fun waitUntilCaptureRunningThenFinish(
        startedAtElapsedMs: Long
    ) {
        if (finishingCaptureTask) return

        val snapshot = CaptureStateStore.snapshot()
        val elapsedMs =
            SystemClock.elapsedRealtime() - startedAtElapsedMs
        val operationState = AgentOperationStore.stateOf(operationId)

        val runningWithFrame =
            snapshot.state == CaptureStateStore.STATE_RUNNING &&
                    snapshot.encodedFrameCount > 0L &&
                    snapshot.frameAgeMs in 0..5_000L &&
                    (
                            snapshot.activeOperationId == operationId ||
                                    operationState ==
                                    AgentOperationStore.STATE_COMPLETED
                            )

        if (runningWithFrame) {
            Log.i(
                TAG,
                "송출 RUNNING 확인. frames=${snapshot.encodedFrameCount} " +
                        "frameAgeMs=${snapshot.frameAgeMs} operationId=$operationId"
            )
            finishCaptureTaskCleanly()
            return
        }

        if (
            AutoCapturePauseStore.isExplicitlyStopped(this) ||
            !AutoCapturePauseStore.isMutationCurrent(
                pauseGeneration
            )
        ) {
            rejectCaptureFlow(
                "capture_pause_changed_while_waiting_for_frame"
            )
            CaptureService.stop(this)
            finishCaptureTaskCleanly(
                cancelPendingRetry = false
            )
            return
        }

        if (
            recoveryGeneration > 0L &&
            !CaptureRecoveryManager.isCurrent(
                operationId,
                recoveryGeneration
            )
        ) {
            Log.i(
                TAG,
                "Stale capture start completion ignored. " +
                        "operationId=$operationId " +
                        "recoveryGeneration=$recoveryGeneration"
            )
            finishCaptureTaskCleanly()
            return
        }

        if (elapsedMs >= WAIT_RUNNING_TIMEOUT_MS) {
            val message = "capture_first_frame_timeout"
            Log.w(
                TAG,
                "$message. state=${snapshot.state} frames=${snapshot.encodedFrameCount} " +
                        "frameAgeMs=${snapshot.frameAgeMs} operationId=$operationId"
            )

            CaptureStateStore.setError(message)
            failRecovery(
                message = message,
                retryable = true,
                detail = "first_frame_timeout"
            )
            CaptureService.stop(this)
            finishCaptureTaskCleanly()
            return
        }

        handler.postDelayed(
            { waitUntilCaptureRunningThenFinish(startedAtElapsedMs) },
            WAIT_RUNNING_INTERVAL_MS
        )
    }

    private fun failOperationOnlyAndFinish(
        message: String,
        retryable: Boolean
    ) {
        Log.w(
            TAG,
            "Capture request rejected without changing active state. " +
                    "message=$message operationId=$operationId"
        )
        failRecovery(
            message = message,
            retryable = retryable,
            detail = "transition_rejected"
        )
        finishCaptureTaskCleanly()
    }

    private fun failAndFinish(
        message: String,
        retryable: Boolean
    ) {
        Log.w(
            TAG,
            "Capture permission flow failed. message=$message reason=$reason operationId=$operationId"
        )
        CaptureStateStore.setError(message)
        failRecovery(
            message = message,
            retryable = retryable,
            detail = "permission_flow"
        )
        finishCaptureTaskCleanly()
    }

    private fun failAndFinishAccordingToSource(
        message: String,
        retryable: Boolean
    ) {
        requested = false
        resultHandled = true
        handler.removeCallbacks(permissionTimeoutRunnable)
        CaptureStateStore.setError(message)
        failRecovery(
            message = message,
            retryable = retryable,
            detail = "permission_flow"
        )
        finishAccordingToSource()
    }

    private fun failRecovery(
        message: String,
        retryable: Boolean,
        detail: String
    ) {
        if (
            recoveryGeneration > 0L &&
            !CaptureRecoveryManager.isCurrent(
                operationId,
                recoveryGeneration
            )
        ) {
            return
        }

        AgentOperationStore.fail(operationId, message, retryable)
        val failure = if (recoveryGeneration > 0L) {
            CaptureRecoveryManager.fail(
                operationId,
                recoveryGeneration
            )
        } else {
            null
        }

        CaptureRecoveryDiagnostics.record(
            context = applicationContext,
            event = "failed",
            operationId = operationId,
            recoveryGeneration = recoveryGeneration,
            trigger = reason,
            explicit = explicit,
            requestOrigin = requestOrigin.wireValue,
            failure = message,
            retryAfterMs = failure?.retryAfterMs ?: 0L,
            elapsedMs = if (flowStartedAtElapsedMs > 0L) {
                (
                        SystemClock.elapsedRealtime() -
                                flowStartedAtElapsedMs
                        ).coerceAtLeast(0L)
            } else {
                0L
            },
            detail = detail
        )
    }

    /**
     * 자동·관리자 요청의 실패는 MainActivity를 전면에 표시하지 않습니다.
     * Agent 로컬 UI에서 명시적으로 시작한 현재 요청만 오류 UI를 보여 줍니다.
     */
    private fun finishAccordingToSource() {
        if (
            CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = requestOrigin,
                explicitlyStopped =
                    AutoCapturePauseStore
                        .isExplicitlyStopped(this),
                expectedPauseGeneration =
                    pauseGeneration,
                currentPauseGeneration =
                    AutoCapturePauseStore
                        .mutationGeneration()
            )
        ) {
            showAgentUiAndFinish()
        } else {
            finishCaptureTaskCleanly()
        }
    }

    private fun showAgentUiAndFinish() {
        if (finishingCaptureTask) return
        if (
            !CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = requestOrigin,
                explicitlyStopped =
                    AutoCapturePauseStore
                        .isExplicitlyStopped(this),
                expectedPauseGeneration =
                    pauseGeneration,
                currentPauseGeneration =
                    AutoCapturePauseStore
                        .mutationGeneration()
            )
        ) {
            finishCaptureTaskCleanly()
            return
        }

        try {
            val agentIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra("suppressAutoStartOnce", true)
            }

            val shown =
                AutoCapturePauseStore.runIfMutationCurrent(
                    pauseGeneration
                ) {
                    startActivity(agentIntent)
                }
            if (!shown) {
                Log.i(
                    TAG,
                    "Agent UI launch suppressed after capture stop race"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Agent UI 표시 실패", e)
        }

        finishCleanly()
    }

    private fun cancelOperationForExternalLaunch() {
        if (
            operationId.isNotBlank() &&
            AgentOperationStore.isPending(operationId)
        ) {
            AgentOperationStore.cancel(
                operationId,
                "capture_ui_deferred_by_storywing_launch"
            )
        }
        if (recoveryGeneration > 0L) {
            CaptureRecoveryManager.cancel(
                operationId,
                recoveryGeneration
            )
        }
    }

    private fun finishForRecoverySupersede(expectedOperationId: String) {
        if (
            finishingCaptureTask ||
            expectedOperationId != operationId
        ) {
            return
        }

        cancelPendingRetryLaunch("instance_recovery_superseded")
        finishingCaptureTask = true
        requested = false
        resultHandled = true
        handler.removeCallbacksAndMessages(null)
        if (AgentOperationStore.isPending(operationId)) {
            AgentOperationStore.cancel(
                operationId,
                "capture_recovery_superseded"
            )
        }
        CaptureRecoveryManager.cancel(operationId, recoveryGeneration)

        try {
            finish()
        } catch (_: Exception) {
        }
    }

    /**
     * 외부 앱을 전면 실행하기 직전에 호출하는 안전 정리 경로입니다.
     * finishAndRemoveTask() 대신 plain finish()만 사용합니다.
     */
    private fun finishForExternalLaunch() {
        if (finishingCaptureTask) return

        cancelPendingRetryLaunch("instance_external_launch")
        finishingCaptureTask = true
        requested = false
        resultHandled = true

        handler.removeCallbacksAndMessages(
            null
        )

        cancelOperationForExternalLaunch()

        AgentUiState.isCapturePermissionActivityAlive =
            false

        try {
            finish()
        } catch (e: Exception) {
            Log.w(
                TAG,
                "CapturePermissionActivity plain finish failed",
                e
            )
        }

        try {
            overridePendingTransition(
                0,
                0
            )
        } catch (_: Exception) {
        }
    }

    /**
     * WPF의 앱 종료 명령이 들어온 경우 권한창과 투명 Activity를
     * 즉시 제거하고 MainActivity를 다시 띄우지 않습니다.
     */
    private fun finishForUiDisable() {
        if (finishingCaptureTask) return

        cancelPendingRetryLaunch("instance_ui_disabled")
        requested = false
        resultHandled = true
        handler.removeCallbacksAndMessages(null)

        if (operationId.isNotBlank() &&
            AgentOperationStore.isPending(operationId)
        ) {
            AgentOperationStore.cancel(
                operationId,
                "ui_disabled_by_app_stop"
            )
        }
        CaptureRecoveryManager.cancel(operationId, recoveryGeneration)

        finishCaptureTaskCleanly()
    }

    private fun finishCleanly() {
        cancelPendingRetryLaunch("activity_finished")
        finishingCaptureTask = true
        handler.removeCallbacksAndMessages(null)

        try {
            finish()
        } catch (_: Exception) {
        }

        try {
            overridePendingTransition(0, 0)
        } catch (_: Exception) {
        }
    }

    private fun finishCaptureTaskCleanly(
        cancelPendingRetry: Boolean = true
    ) {
        if (finishingCaptureTask) return
        if (cancelPendingRetry) {
            cancelPendingRetryLaunch(
                "capture_task_finished"
            )
        }
        finishingCaptureTask = true

        handler.removeCallbacksAndMessages(null)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                finishAndRemoveTask()
            } else {
                finish()
            }
        } catch (e: Exception) {
            Log.w(TAG, "finishAndRemoveTask 실패, finish로 대체", e)
            try {
                finish()
            } catch (_: Exception) {
            }
        }

        try {
            overridePendingTransition(0, 0)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        if (currentRef?.get() === this) {
            currentRef = null
        }

        AgentUiState.isCapturePermissionActivityAlive = false
        handler.removeCallbacksAndMessages(null)

        if (
            !isChangingConfigurations &&
            !resultHandled &&
            requested &&
            AgentOperationStore.isPending(operationId)
        ) {
            failRecovery(
                message = "permission_activity_destroyed",
                retryable = true,
                detail = "activity_destroyed"
            )
        }

        super.onDestroy()
    }
}