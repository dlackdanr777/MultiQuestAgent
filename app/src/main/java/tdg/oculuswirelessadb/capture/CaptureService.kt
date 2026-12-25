package tdg.oculuswirelessadb.capture

import tdg.oculuswirelessadb.BuildConfig
import org.json.JSONObject
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tdg.oculuswirelessadb.agent.AgentOperationStore
import tdg.oculuswirelessadb.agent.AutoCapturePauseStore
import tdg.oculuswirelessadb.agent.AgentStatus
import tdg.oculuswirelessadb.agent.CaptureRecoveryDiagnostics
import tdg.oculuswirelessadb.agent.CaptureRecoveryManager
import tdg.oculuswirelessadb.rtsp.RtspH264TcpServer
import java.util.concurrent.Executors

class CaptureService : Service() {

    companion object {
        @Volatile
        private var cadence: EncoderCadence? = null

        internal fun lastSent(generation: Int): Long {
            val sample = cadence ?: return 0L
            return if (sample.generation == generation) sample.sentAt else 0L
        }

        internal fun cadenceStatus(generation: Int): JSONObject? {
            val current = cadence ?: return null
            if (current.generation != generation || !isServiceAlive || isCleanupInProgress) return null
            val sample = current.snapshot(SystemClock.elapsedRealtime())
            if (current !== cadence || sample.target <= 0) return null
            return JSONObject()
                .put("generation", generation)
                .put("profile", BuildConfig.MQ_CADENCE)
                .put("targetFps", sample.target)
                .put("cap", sample.cap)
                .put("powerProfile", BuildConfig.MQ_POWER)
                .put("classroom", current.classroom)
                .put("width", current.width)
                .put("height", current.height)
                .put("bitrate", current.bitrate)
                .put("codecName", current.codecName)
                .put("codecKind", current.codecKind)
                .put("codecSelection", current.selection)
                .put("borrowedUnits", current.borrowedUnits)
                .put("avoidedPayloadBytes", current.avoidedPayloadBytes)
                .put("outputFps", if (sample.fps >= 0) sample.fps else JSONObject.NULL)
                .put("outputBuffers", sample.frames)
                .put("outputSpanMs", sample.spanMs)
                .put("syncFrames", sample.keys)
                .put("lastSyncAgeMs", sample.keyAgeMs)
                .put("periodicDeferred", sample.skipped)
                .put("periodicSent", sample.requested)
        }

        const val ACTION_START = "tdg.oculuswirelessadb.capture.START"
        const val ACTION_STOP = "tdg.oculuswirelessadb.capture.STOP"
        const val ACTION_REPAIR_TRANSPORT =
            "tdg.oculuswirelessadb.capture.REPAIR_TRANSPORT"
        const val EXTRA_RESULT_CODE = "RESULT_CODE"
        const val EXTRA_DATA = "DATA"
        const val EXTRA_OPERATION_ID = "OPERATION_ID"
        const val EXTRA_START_REASON = "START_REASON"
        const val EXTRA_RECOVERY_GENERATION = "RECOVERY_GENERATION"
        const val EXTRA_PAUSE_GENERATION = "PAUSE_GENERATION"
        const val EXTRA_STREAM_GENERATION = "STREAM_GENERATION"

        private const val TAG = "MQ-Capture"

        private const val NOTIFICATION_ID = 24002
        private const val CHANNEL_ID = "multiquest_capture"

        private const val RTSP_PORT = 8554

        private const val MAX_MULTI_WIDTH = 960
        private const val MAX_MULTI_HEIGHT = 540
        private const val MAX_MULTI_FPS = 15
        private const val MAX_MULTI_BITRATE = 800_000

        private const val PERIODIC_KEYFRAME_INTERVAL_MS = 3_000L
        private const val PERIODIC_KEYFRAME_JITTER_RANGE_MS = 1_500L
        private const val CLIENT_CONNECT_KEYFRAME_JITTER_RANGE_MS = 700L

        private const val MIN_KEYFRAME_REQUEST_INTERVAL_MS = 700L

        private const val I_FRAME_INTERVAL_SECONDS = 3

        // 권한 Activity / MainActivity가 뒤로 빠진 뒤 VirtualDisplay 생성
        private const val VIRTUAL_DISPLAY_START_DELAY_MS = 1_200L

        @Volatile
        var isServiceAlive: Boolean = false
            private set

        @Volatile
        var isCleanupInProgress: Boolean = false
            private set

        /** 기존 호출부 호환용입니다. 실제 송출 여부는 CaptureStateStore로 판단하십시오. */
        val isRunning: Boolean
            get() = isServiceAlive

        fun start(
            context: Context,
            resultCode: Int,
            data: Intent,
            operationId: String = "",
            reason: String = "",
            recoveryGeneration: Long = 0L,
            expectedPauseGeneration: Long =
                AutoCapturePauseStore.mutationGeneration()
        ) {
            val intent = Intent(context, CaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
                putExtra(EXTRA_OPERATION_ID, operationId)
                putExtra(EXTRA_START_REASON, reason)
                putExtra(EXTRA_RECOVERY_GENERATION, recoveryGeneration)
                putExtra(
                    EXTRA_PAUSE_GENERATION,
                    expectedPauseGeneration
                )
            }

            ContextCompat.startForegroundService(context, intent)
        }

        fun requestTransportRepair(
            context: Context,
            streamGeneration: Int,
            reason: String
        ): Boolean {
            if (!isServiceAlive || isCleanupInProgress) {
                return false
            }

            val intent = Intent(context, CaptureService::class.java).apply {
                action = ACTION_REPAIR_TRANSPORT
                putExtra(EXTRA_STREAM_GENERATION, streamGeneration)
                putExtra(EXTRA_START_REASON, reason)
            }

            return try {
                context.startService(intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "transport repair dispatch failed", e)
                false
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CaptureService::class.java).apply {
                action = ACTION_STOP
            }

            try {
                context.startService(intent)
            } catch (_: Exception) {
                context.stopService(Intent(context, CaptureService::class.java))
            }
        }

        suspend fun awaitFullyStopped(timeoutMs: Long = 8_000L): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)

            while (SystemClock.elapsedRealtime() < deadline) {
                if (!isServiceAlive && !isCleanupInProgress) {
                    return true
                }
                delay(100L)
            }

            return !isServiceAlive && !isCleanupInProgress
        }
    }

    private data class EncoderConfig(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int
    )

    private data class CaptureSessionIdentity(
        val lifecycleGeneration: Long,
        val streamGeneration: Int,
        val operationId: String,
        val recoveryGeneration: Long,
        val pauseGeneration: Long,
        val startReason: String
    ) {
        val meter = EncoderCadence(streamGeneration)

        fun trace(event: String) {
            Log.i(TAG, "captureTrace elapsed=${SystemClock.elapsedRealtime()} " +
                "op=$operationId lifecycle=$lifecycleGeneration stream=$streamGeneration " +
                "recovery=$recoveryGeneration intent=$pauseGeneration event=$event")
        }
    }

    private data class FirstFrameCompletion(
        val operationId: String,
        val recoveryGeneration: Long,
        val startReason: String,
        val explicit: Boolean,
        val elapsedMs: Long
    )

    private data class PendingStopRequest(
        val generation: Long,
        val finalState: String,
        val stopProjection: Boolean,
        val errorMessage: String,
        val reason: String
    )

    @Volatile
    private var projection: MediaProjection? = null

    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var encoder: MediaCodec? = null
    private var drainJob: Job? = null

    @Volatile
    private var inputSurface: Surface? = null

    @Volatile
    private var captureOutputSurfaceAttached = false

    @Volatile
    private var rtspServer: RtspH264TcpServer? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val captureExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mq-capture-ops").apply {
            isDaemon = true
        }
    }

    private val captureDispatcher = captureExecutor.asCoroutineDispatcher()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isStopping = false

    @Volatile
    private var startScheduled = false

    @Volatile
    private var stopSelfWhenCleanupDone = false

    @Volatile
    private var pendingStopRequest: PendingStopRequest? = null

    @Volatile
    private var lifecycleGeneration = 0L

    @Volatile
    private var activeOperationId: String = ""

    @Volatile
    private var activeStartReason: String = ""

    @Volatile
    private var activeRecoveryGeneration: Long = 0L

    @Volatile
    private var activeStreamGeneration: Int = 0

    private val sessionIdentityLock = Any()

    @Volatile
    private var activeSessionIdentity: CaptureSessionIdentity? = null

    private var pendingStartRunnable: Runnable? = null

    private val rtspClientLock = Any()

    @Volatile
    private var activeRtspClientCount = 0
    private val connectedRtspClientIds =
        mutableSetOf<Long>()

    @Volatile
    private var lastKeyFrameRequestAtMs = 0L

    private var keyFrameRequestJob: Job? = null
    private val pendingRtspKeyframeRequests =
        PendingRtspKeyframeRequests<Runnable>()

    override fun onCreate() {
        super.onCreate()
        isServiceAlive = true
        isCleanupInProgress = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REPAIR_TRANSPORT) {
            val expectedStreamGeneration =
                intent.getIntExtra(EXTRA_STREAM_GENERATION, 0)
            val repairReason =
                intent.getStringExtra(EXTRA_START_REASON).orEmpty()
            val current = CaptureStateStore.snapshot()

            if (
                isStopping ||
                isCleanupInProgress ||
                encoder == null ||
                current.state != CaptureStateStore.STATE_RUNNING ||
                current.streamGeneration != expectedStreamGeneration
            ) {
                Log.i(
                    TAG,
                    "Transport repair ignored. reason=$repairReason " +
                            "expectedGeneration=$expectedStreamGeneration " +
                            "currentGeneration=${current.streamGeneration} " +
                            "state=${current.state}"
                )
                return START_NOT_STICKY
            }

            requestKeyFrame("transport_repair_$repairReason")
            return START_NOT_STICKY
        }

        if (intent == null || intent.action == ACTION_STOP) {
            cancelPendingStart()

            stopCaptureAsync(
                finalState = CaptureStateStore.STATE_STOPPED,
                stopProjection = true,
                stopSelfAfter = true,
                reason = "ACTION_STOP"
            )

            return START_NOT_STICKY
        }

        if (intent.action == ACTION_START) {
            val operationId = intent.getStringExtra(EXTRA_OPERATION_ID).orEmpty()
            val startReason = intent.getStringExtra(EXTRA_START_REASON).orEmpty()
            val recoveryGeneration =
                intent.getLongExtra(EXTRA_RECOVERY_GENERATION, 0L)
            val expectedPauseGeneration =
                intent.getLongExtra(
                    EXTRA_PAUSE_GENERATION,
                    AutoCapturePauseStore.mutationGeneration()
                )
            val state = CaptureStateStore.state

            if (
                !AutoCapturePauseStore
                    .isMutationCurrent(expectedPauseGeneration) ||
                AutoCapturePauseStore
                    .isExplicitlyStopped(applicationContext)
            ) {
                if (operationId.isNotBlank()) {
                    AgentOperationStore.cancel(
                        operationId,
                        "capture_stop_generation_changed"
                    )
                }
                if (recoveryGeneration > 0L) {
                    CaptureRecoveryManager.cancel(
                        operationId,
                        recoveryGeneration
                    )
                }
                stopSelf()
                return START_NOT_STICKY
            }

            if (
                isStopping ||
                isCleanupInProgress ||
                state == CaptureStateStore.STATE_STARTING ||
                state == CaptureStateStore.STATE_RUNNING ||
                startScheduled
            ) {
                Log.w(
                    TAG,
                    "ACTION_START ignored: already starting/running. " +
                            "state=$state, startScheduled=$startScheduled"
                )

                if (
                    operationId.isNotBlank() &&
                    operationId != activeOperationId
                ) {
                    if (state == CaptureStateStore.STATE_RUNNING) {
                        AgentOperationStore.fail(
                            operationId,
                            "capture_session_already_active",
                            retryable = true
                        )
                    } else {
                        AgentOperationStore.fail(
                            operationId,
                            "capture_start_already_in_progress",
                            retryable = true
                        )
                    }
                    if (recoveryGeneration > 0L) {
                        CaptureRecoveryManager.fail(
                            operationId,
                            recoveryGeneration
                        )
                    }
                }

                return START_NOT_STICKY
            }

            tdg.oculuswirelessadb.agent.KeepAliveController.restoreAfterIdle(applicationContext)
            val startGeneration = bumpLifecycleGeneration()

            isServiceAlive = true
            isCleanupInProgress = false
            isStopping = false
            lastKeyFrameRequestAtMs = 0L

            startAsForeground("화면 송출 준비 중...")

            val sessionIdentity =
                synchronized(sessionIdentityLock) {
                    val streamGeneration =
                        CaptureStateStore.startNewSession(operationId)
                    val identity = CaptureSessionIdentity(
                        lifecycleGeneration = startGeneration,
                        streamGeneration = streamGeneration,
                        operationId = operationId,
                        recoveryGeneration = recoveryGeneration,
                        pauseGeneration = expectedPauseGeneration,
                        startReason = startReason
                    )

                    activeOperationId = operationId
                    activeStartReason = startReason
                    activeRecoveryGeneration = recoveryGeneration
                    activeStreamGeneration = streamGeneration
                    activeSessionIdentity = identity
                    cadence = identity.meter
                    identity
                }
            sessionIdentity.trace("service_start")
            if (operationId.isNotBlank()) {
                AgentOperationStore.markStarting(
                    operationId,
                    "CaptureService ACTION_START"
                )
            }

            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)

            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_DATA)
            }

            if (resultCode == Activity.RESULT_OK && data != null) {
                scheduleStartCapture(
                    resultCode = resultCode,
                    data = data,
                    sessionIdentity = sessionIdentity
                )
            } else {
                val message = "invalid_media_projection_result"
                Log.w(TAG, "$message. resultCode=$resultCode, data=$data")
                CaptureStateStore.setError(message)
                if (operationId.isNotBlank()) {
                    AgentOperationStore.fail(
                        operationId,
                        message,
                        retryable = true
                    )
                }
                if (recoveryGeneration > 0L) {
                    val recoveryEnd = CaptureRecoveryManager.fail(
                        operationId,
                        recoveryGeneration
                    )
                    CaptureRecoveryDiagnostics.record(
                        context = this@CaptureService,
                        event = "failed",
                        operationId = operationId,
                        recoveryGeneration = recoveryGeneration,
                        trigger = startReason,
                        failure = message,
                        retryAfterMs = recoveryEnd?.retryAfterMs ?: 0L,
                        elapsedMs = recoveryEnd
                            ?.session
                            ?.let {
                                (
                                        SystemClock.elapsedRealtime() -
                                                it.startedAtElapsedMs
                                        ).coerceAtLeast(0L)
                            } ?: 0L
                    )
                }
                activeRecoveryGeneration = 0L
                activeStreamGeneration = 0
                synchronized(sessionIdentityLock) {
                    if (activeSessionIdentity === sessionIdentity) {
                        activeSessionIdentity = null
                    }
                }
                stopForegroundCompat()
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun bumpLifecycleGeneration(): Long =
        synchronized(sessionIdentityLock) {
            lifecycleGeneration += 1L
            lifecycleGeneration
        }

    private fun scheduleStartCapture(
        resultCode: Int,
        data: Intent,
        sessionIdentity: CaptureSessionIdentity
    ) {
        cancelPendingStart()

        val runnable = Runnable {
            startScheduled = false

            serviceScope.launch(captureDispatcher) {
                if (
                    sessionIdentity.lifecycleGeneration !=
                            lifecycleGeneration ||
                    activeSessionIdentity != sessionIdentity
                ) {
                    Log.i(
                        TAG,
                        "startCapture skipped: stale generation. " +
                                "generation=" +
                                sessionIdentity.lifecycleGeneration +
                                " current=$lifecycleGeneration"
                    )
                    return@launch
                }

                startCaptureInternal(
                    resultCode = resultCode,
                    data = data,
                    sessionIdentity = sessionIdentity
                )
            }
        }

        pendingStartRunnable = runnable
        startScheduled = true

        mainHandler.postDelayed(
            runnable,
            VIRTUAL_DISPLAY_START_DELAY_MS
        )
    }

    private fun cancelPendingStart() {
        pendingStartRunnable?.let {
            try {
                mainHandler.removeCallbacks(it)
            } catch (_: Exception) {
            }
        }

        pendingStartRunnable = null
        startScheduled = false
    }

    private fun startCaptureInternal(
        resultCode: Int,
        data: Intent,
        sessionIdentity: CaptureSessionIdentity
    ) {
        try {
            Log.i(
                TAG,
                "startCapture begin. " +
                        "generation=" +
                        sessionIdentity.lifecycleGeneration +
                        " reason=${sessionIdentity.startReason} " +
                        "operationId=${sessionIdentity.operationId}"
            )

            isCleanupInProgress = true
            cleanupCaptureResources(stopProjection = true)

            if (!isCurrentSession(sessionIdentity)) {
                Log.i(
                    TAG,
                    "startCapture aborted after cleanup: stale generation. " +
                            "generation=" +
                            sessionIdentity.lifecycleGeneration +
                            " current=$lifecycleGeneration"
                )
                return
            }

            isCleanupInProgress = false
            val projectionManager =
                getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

            val mediaProjection =
                projectionManager.getMediaProjection(
                    resultCode,
                    data
                ) ?: throw IllegalStateException(
                    "MediaProjection 획득 실패"
                )

            projection = mediaProjection
            sessionIdentity.trace("projection_acquired")

            val callbackGeneration =
                sessionIdentity.lifecycleGeneration
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!isCurrentSession(sessionIdentity) || projection !== mediaProjection) {
                        Log.i(
                            TAG,
                            "Stale MediaProjection callback ignored. callbackGeneration=$callbackGeneration current=$lifecycleGeneration"
                        )
                        return
                    }

                    Log.w(TAG, "MediaProjection onStop() called by system")

                    val operationId = activeOperationId
                    if (operationId.isNotBlank()) {
                        AgentOperationStore.fail(
                            operationId,
                            "media_projection_stopped",
                            retryable = true
                        )
                    }

                    stopCaptureAsync(
                        finalState = CaptureStateStore.STATE_IDLE,
                        stopProjection = false,
                        stopSelfAfter = true,
                        reason = "MEDIA_PROJECTION_ON_STOP"
                    )
                }
            }

            projectionCallback = callback
            mediaProjection.registerCallback(callback, mainHandler)
            sessionIdentity.trace("callback_registered")

            resetRtspClientTracking()

            val server = RtspH264TcpServer(RTSP_PORT).apply {
                val streamMeter = sessionIdentity.meter
                onVideoWritten = {
                    val firstPicture = streamMeter.sentAt == 0L
                    streamMeter.sentAt = SystemClock.elapsedRealtime()
                    if (firstPicture) mainHandler.post {
                        if (isCurrentSession(sessionIdentity)) ClassroomDisplay.tick(applicationContext)
                    }
                }
                onLastTeardown = {
                    mainHandler.post {
                        if (isCurrentSession(sessionIdentity) && CaptureStateStore.rtspClientCount == 0) {
                            streamMeter.sentAt = 0L
                            ClassroomDisplay.end("teardown")
                        }
                    }
                }
                onClientConnected = { clientId ->
                    mainHandler.post {
                        if (!isCurrentSession(sessionIdentity)) return@post
                        handleRtspClientConnected(
                            clientId,
                            sessionIdentity
                        )
                    }
                }

                onClientDisconnected = { clientId ->
                    mainHandler.post {
                        if (!isCurrentSession(sessionIdentity)) return@post
                        handleRtspClientDisconnected(
                            clientId,
                            sessionIdentity
                        )
                    }
                }

                onStaticKeyframeReplayed = {
                    if (isCurrentSession(sessionIdentity)) {
                        CaptureStateStore.recordStaticFrameReplay(
                            sessionIdentity.streamGeneration
                        )
                    }
                }

                start()
            }

            rtspServer = server
            sessionIdentity.trace("rtsp_started")

            val saved = CaptureStateStore.snapshot()
            val original = selectEncoderConfig(saved)
            var config = original
            var codec = MediaCodec.createEncoderByType(
                MediaFormat.MIMETYPE_VIDEO_AVC
            )
            encoder = codec
            sessionIdentity.trace("codec_selected name=${codec.name}")

            fun encoderFormat(limit: Boolean) = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                config.width,
                config.height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )

                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                if (limit) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, config.fps.toFloat())
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)

                try {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    )
                } catch (_: Exception) {
                }

                try {
                    setInteger(
                        MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                    )
                    setInteger(
                        MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.AVCLevel31
                    )
                } catch (_: Exception) {
                }

                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    !codec.name.equals(
                        "c2.android.avc.encoder",
                        ignoreCase = true
                    )
                ) {
                    try {
                        setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    } catch (_: Exception) {
                    }
                }
            }

            // Only retry during initial setup, before creating any VirtualDisplay.
            fun prepare(limit: Boolean): android.view.Surface {
                codec.configure(encoderFormat(limit), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                sessionIdentity.trace("configured")
                val created = codec.createInputSurface()
                inputSurface = created
                sessionIdentity.trace("input_surface valid=${created.isValid}")
                check(created.isValid) { "INVALID_INPUT_SURFACE" }
                codec.start()
                return created
            }

            // Only the ordinary S/T/VW preset is eligible. Never mutate persisted settings.
            val meter = sessionIdentity.meter
            if (ClassroomPolicy.canReduce(BuildConfig.MQ_CLASSROOM, BuildConfig.MQ_POWER,
                    BuildConfig.MQ_CADENCE, saved.width, saved.height, saved.fps, saved.bitrate)) {
                config = EncoderConfig(ClassroomPolicy.WIDTH, ClassroomPolicy.HEIGHT,
                    ClassroomPolicy.FPS, ClassroomPolicy.BITRATE)
                val supported = try {
                    val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    caps.videoCapabilities?.areSizeAndRateSupported(
                        config.width, config.height, config.fps.toDouble()) == true &&
                        caps.isFormatSupported(encoderFormat(false))
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Classroom format probe failed", e)
                    false
                }
                if (!supported) config = original
                meter.classroom = if (supported) "lesson" else "unsupported"
            }
            val limit = BuildConfig.MQ_CADENCE == "full"
            var cap = if (limit) "requested" else "off"
            fun discardCandidate() {
                codec.release()
                encoder = null
                inputSurface?.release()
                inputSurface = null
                check(isCurrentSession(sessionIdentity)) { "STALE_ENCODER_SETUP" }
            }

            // One optional named candidate, then the original T setup and cap fallback.
            val candidate = if (BuildConfig.MQ_POWER == "hardware")
                EncoderPreference.candidate(codec, encoderFormat(false)) else null
            var preferred: android.view.Surface? = null
            if (candidate != null && isCurrentSession(sessionIdentity)) {
                discardCandidate()
                try {
                    codec = MediaCodec.createByCodecName(candidate)
                    encoder = codec
                    preferred = prepare(limit)
                    sessionIdentity.meter.selection = "preferred"
                } catch (failure: Exception) {
                    if (failure !is java.io.IOException && failure !is RuntimeException) throw failure
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    if (encoder != null) discardCandidate()
                    if (!isCurrentSession(sessionIdentity)) throw failure
                    sessionIdentity.trace("hw_retry cause=${failure.javaClass.simpleName}")
                    sessionIdentity.meter.selection = "default_fallback"
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    encoder = codec
                }
            }
            check(isCurrentSession(sessionIdentity)) { "STALE_ENCODER_SETUP" }
            // At most one extra setup. Hardware profile and reduced format are mutually exclusive.
            if (config != original) {
                try {
                    preferred = prepare(limit)
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException ||
                        (failure !is RuntimeException && failure !is java.io.IOException) ||
                        !isCurrentSession(sessionIdentity)) throw failure
                    sessionIdentity.trace("classroom_fallback cause=${failure.javaClass.simpleName}")
                    discardCandidate()
                    config = original
                    meter.classroom = "setup_fallback"
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    encoder = codec
                }
            }
            val surface = preferred ?: try {
                prepare(limit)
            } catch (failure: RuntimeException) {
                if (!limit || !isCurrentSession(sessionIdentity) ||
                    (failure !is IllegalArgumentException && failure !is MediaCodec.CodecException)
                ) throw failure
                sessionIdentity.trace("fps_cap_retry cause=${failure.javaClass.simpleName}")
                discardCandidate()
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder = codec
                cap = "fallback"
                prepare(false)
            }
            sessionIdentity.meter.codecName = codec.name
            sessionIdentity.meter.codecKind = EncoderPreference.kind(codec)
            meter.width = config.width
            meter.height = config.height
            meter.bitrate = config.bitrate
            sessionIdentity.meter.configured(config.fps, cap)
            sessionIdentity.trace("codec_started")
            sessionIdentity.trace("cadence profile=${BuildConfig.MQ_CADENCE} cap=$cap target=${config.fps}")

            val display =
                mediaProjection.createVirtualDisplay(
                    "MultiQuest",
                    config.width,
                    config.height,
                    resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    null,
                    null,
                    null
                )

            checkNotNull(display) { "VIRTUAL_DISPLAY_SETUP_FAILED" }
            sessionIdentity.trace("display_created id=${display.display.displayId}")
            // On API 34 the initial ON event can precede ContentRecordingSession registration.
            // Attach only after createVirtualDisplay returns, so ON triggers recording.
            virtualDisplay = display
            check(isCurrentSession(sessionIdentity) && surface.isValid) { "STALE_CAPTURE_SURFACE" }
            display.setSurface(surface)
            captureOutputSurfaceAttached = true
            sessionIdentity.trace("display_attached id=${display.display.displayId} valid=${surface.isValid}")

            val ip = AgentStatus.currentIpv4(this) ?: "0.0.0.0"
            if (
                !isCurrentSession(sessionIdentity)
            ) {
                throw IllegalStateException(
                    "STALE_STREAM_GENERATION_DURING_START"
                )
            }

            // 중요:
            // 매 캡처 세션마다 RTSP URL을 바꿉니다.
            // WPF가 같은 URL의 오래된 검은 화면 세션을 계속 물고 있는 문제를 줄이기 위한 처리입니다.
            CaptureStateStore.rtspUrl =
                "rtsp://$ip:$RTSP_PORT/live/" +
                        sessionIdentity.streamGeneration

            Log.i(
                TAG,
                "Capture started. " +
                        "encoder=${config.width}x${config.height}, " +
                        "fps=${config.fps}, bitrate=${config.bitrate}, " +
                        "rtsp=${CaptureStateStore.rtspUrl}, " +
                        "generation=${sessionIdentity.lifecycleGeneration}, " +
                        "streamGeneration=${sessionIdentity.streamGeneration}"
            )

            updateNotification("프레임 대기 중: ${CaptureStateStore.rtspUrl}")

            drainJob = serviceScope.launch {
                drainEncoder(sessionIdentity, codec, server)
            }
        } catch (e: Exception) {
            if (!isCurrentSession(sessionIdentity)) {
                Log.i(
                    TAG,
                    "startCapture failure ignored for stale session. " +
                            "operationId=${sessionIdentity.operationId} " +
                            "streamGeneration=" +
                            sessionIdentity.streamGeneration
                )
                return
            }

            Log.e(TAG, "startCapture failed", e)

            isCleanupInProgress = false

            val operationId = sessionIdentity.operationId
            if (operationId.isNotBlank()) {
                AgentOperationStore.fail(
                    operationId,
                    e.message ?: e.javaClass.simpleName,
                    retryable = true
                )
            }

            mainHandler.post {
                if (!isCurrentSession(sessionIdentity)) return@post
                stopCaptureAsync(
                    finalState = CaptureStateStore.STATE_ERROR,
                    stopProjection = true,
                    stopSelfAfter = true,
                    errorMessage = e.message ?: e.javaClass.simpleName,
                    reason = "START_CAPTURE_FAILED"
                )
            }
        }
    }

    private fun selectEncoderConfig(saved: CaptureStateStore.Snapshot): EncoderConfig {
        val requestedWidth = safePositive(saved.width, MAX_MULTI_WIDTH)
        val requestedHeight = safePositive(saved.height, MAX_MULTI_HEIGHT)
        val requestedFps = safePositive(saved.fps, MAX_MULTI_FPS)
        val requestedBitrate = safePositive(saved.bitrate, MAX_MULTI_BITRATE)

        val width = alignEven(minOf(requestedWidth, MAX_MULTI_WIDTH))
        val height = alignEven(minOf(requestedHeight, MAX_MULTI_HEIGHT))
        val fps = minOf(requestedFps, MAX_MULTI_FPS).coerceAtLeast(5)
        val bitrate = minOf(requestedBitrate, MAX_MULTI_BITRATE).coerceAtLeast(300_000)

        Log.i(
            TAG,
            "Encoder config selected. " +
                    "requested=${requestedWidth}x${requestedHeight}/${requestedFps}fps/${requestedBitrate}bps, " +
                    "actual=${width}x${height}/${fps}fps/${bitrate}bps"
        )

        return EncoderConfig(
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate
        )
    }

    private fun safePositive(value: Int, fallback: Int): Int {
        return if (value > 0) value else fallback
    }

    private fun alignEven(value: Int): Int {
        return if (value % 2 == 0) value else value - 1
    }

    private fun handleRtspClientConnected(
        clientId: Long,
        sessionIdentity: CaptureSessionIdentity
    ) {
        if (isStopping) return

        val clientCountAfter: Int

        synchronized(rtspClientLock) {
            connectedRtspClientIds.add(clientId)
            activeRtspClientCount =
                connectedRtspClientIds.size
            clientCountAfter =
                activeRtspClientCount
        }

        CaptureStateStore.updateRtspClientCount(clientCountAfter)

        val jitter = deviceJitterMs(CLIENT_CONNECT_KEYFRAME_JITTER_RANGE_MS)

        Log.i(
            TAG,
            "RTSP client connected. " +
                "clientId=$clientId activeClients=$clientCountAfter, " +
                "keyframeJitter=${jitter}ms"
        )

        scheduleCaptureOutputSurfaceSync(
            sessionIdentity,
            "rtsp_client_connected"
        )
        scheduleClientKeyFrameRequest(
            sessionIdentity,
            clientId = clientId,
            reason = "rtsp_client_connected_300ms_jittered",
            delayMs = 300L + jitter
        )
        scheduleClientKeyFrameRequest(
            sessionIdentity,
            clientId = clientId,
            reason = "rtsp_client_connected_1200ms_jittered",
            delayMs = 1200L + jitter
        )
        scheduleClientKeyFrameRequest(
            sessionIdentity,
            clientId = clientId,
            reason = "rtsp_client_connected_2200ms_jittered",
            delayMs = 2200L + jitter
        )

        startPeriodicKeyFrameRequests(sessionIdentity)
    }

    private fun scheduleClientKeyFrameRequest(
        sessionIdentity: CaptureSessionIdentity,
        clientId: Long,
        reason: String,
        delayMs: Long
    ) {
        lateinit var request: Runnable
        request = Runnable {
            if (
                !pendingRtspKeyframeRequests.consume(
                    clientId,
                    request
                )
            ) {
                return@Runnable
            }

            val hasClient = synchronized(rtspClientLock) {
                clientId in connectedRtspClientIds
            }
            if (!hasClient || !isCurrentSession(sessionIdentity)) {
                return@Runnable
            }

            requestKeyFrame(reason)
        }

        synchronized(rtspClientLock) {
            if (
                isStopping ||
                clientId !in connectedRtspClientIds
            ) {
                return
            }
            pendingRtspKeyframeRequests.add(
                clientId,
                request
            )
            mainHandler.postDelayed(request, delayMs)
        }
    }

    private fun handleRtspClientDisconnected(
        clientId: Long,
        sessionIdentity: CaptureSessionIdentity
    ) {
        val clientCountAfter: Int

        synchronized(rtspClientLock) {
            connectedRtspClientIds.remove(clientId)
            activeRtspClientCount =
                connectedRtspClientIds.size
            clientCountAfter =
                activeRtspClientCount
        }

        CaptureStateStore.updateRtspClientCount(clientCountAfter)
        cancelDelayedClientKeyFrameRequests(clientId)

        Log.i(
            TAG,
            "RTSP client disconnected. " +
                "clientId=$clientId activeClients=$clientCountAfter"
        )

        if (clientCountAfter <= 0) {
            stopPeriodicKeyFrameRequests()
            scheduleCaptureOutputSurfaceSync(
                sessionIdentity,
                "last_rtsp_client_disconnected"
            )
        }
    }

    private fun hasActiveRtspClient(): Boolean =
        synchronized(rtspClientLock) {
            activeRtspClientCount > 0
        }

    private fun scheduleCaptureOutputSurfaceSync(
        sessionIdentity: CaptureSessionIdentity,
        reason: String
    ) {
        mainHandler.post {
            if (
                isStopping ||
                !isCurrentSession(sessionIdentity)
            ) {
                return@post
            }

            val shouldAttach = CaptureOutputPolicy.shouldAttach(
                hasActiveRtspClient(), CaptureStateStore.encodedFrameCount
            )
            if (
                shouldAttach ==
                    captureOutputSurfaceAttached
            ) {
                return@post
            }

            val display = virtualDisplay
            val surface = inputSurface
            if (
                display == null ||
                shouldAttach && surface == null
            ) {
                Log.w(
                    TAG,
                    "Capture output surface sync deferred. " +
                        "reason=$reason attach=$shouldAttach"
                )
                return@post
            }

            try {
                display.setSurface(
                    if (shouldAttach) {
                        surface
                    } else {
                        null
                    }
                )
                captureOutputSurfaceAttached =
                    shouldAttach
                Log.i(
                    TAG,
                    "Capture output surface changed. " +
                        "reason=$reason attach=$shouldAttach"
                )
            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "Capture output surface sync failed. " +
                        "reason=$reason attach=$shouldAttach",
                    e
                )
            }
        }
    }

    private fun cancelDelayedClientKeyFrameRequests(clientId: Long) {
        pendingRtspKeyframeRequests
            .cancelClient(clientId)
            .forEach { request ->
                mainHandler.removeCallbacks(request)
            }
    }

    private fun cancelAllDelayedKeyFrameRequests() {
        pendingRtspKeyframeRequests
            .cancelAll()
            .forEach { request ->
                mainHandler.removeCallbacks(request)
            }
    }

    private fun resetRtspClientTracking() {
        cancelAllDelayedKeyFrameRequests()

        synchronized(rtspClientLock) {
            connectedRtspClientIds.clear()
            activeRtspClientCount = 0
        }

        CaptureStateStore.updateRtspClientCount(0)

        stopPeriodicKeyFrameRequests()
    }

    private fun startPeriodicKeyFrameRequests(identity: CaptureSessionIdentity) {
        if (keyFrameRequestJob?.isActive == true) return

        keyFrameRequestJob = serviceScope.launch {
            val firstJitter = deviceJitterMs(PERIODIC_KEYFRAME_JITTER_RANGE_MS)

            Log.i(
                TAG,
                "Periodic IDR request job started. " +
                        "interval=${PERIODIC_KEYFRAME_INTERVAL_MS}ms, firstJitter=${firstJitter}ms"
            )

            if (firstJitter > 0) {
                delay(firstJitter)
            }

            val interval = PERIODIC_KEYFRAME_INTERVAL_MS +
                deviceJitterMs(PERIODIC_KEYFRAME_JITTER_RANGE_MS)
            while (isActive && isCurrentSession(identity)) {
                // Decide and request on the same thread as other sync requests.
                val waitMs = withContext(Dispatchers.Main.immediate) {
                    if (!isCurrentSession(identity) || !hasActiveRtspClient()) {
                        return@withContext 0L
                    }
                    val defer = if (BuildConfig.MQ_CADENCE == "observe") 0L
                        else identity.meter.deferMs(SystemClock.elapsedRealtime(), interval)
                    if (defer > 0L) {
                        defer
                    } else {
                        requestKeyFrame("periodic_idr_jittered")
                        interval
                    }
                }
                if (waitMs <= 0L) break
                delay(waitMs)
            }

            Log.i(TAG, "Periodic IDR request job finished")
        }
    }

    private fun stopPeriodicKeyFrameRequests() {
        try {
            keyFrameRequestJob?.cancel()
        } catch (_: Exception) {
        }

        keyFrameRequestJob = null
    }

    private fun drainEncoder(
        sessionIdentity: CaptureSessionIdentity,
        currentEncoder: MediaCodec,
        server: RtspH264TcpServer
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        var emptyPolls = 0
        var firstOutput = true
        var firstKey = true
        var firstConfig = true
        sessionIdentity.trace("drain_start")
        sessionIdentity.trace("dequeue_begin")

        try {
            while (
                serviceScope.isActive &&
                !isStopping &&
                isCurrentSession(sessionIdentity)
            ) {
                val index = try {
                    currentEncoder.dequeueOutputBuffer(
                        bufferInfo,
                        // Upper bound only. The codec returns as soon as an output is ready.
                        // Keep startup diagnostics and disconnected behavior unchanged.
                        when {
                            !hasActiveRtspClient() -> 100_000L
                            firstOutput -> 10_000L
                            else -> 40_000L
                        }
                    )
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "MediaCodec is already stopped", e)
                    break
                }

                if (index < 0 && !isCurrentSession(sessionIdentity)) break
                when {
                    index >= 0 -> {
                        if (
                            !isCurrentSession(sessionIdentity)
                        ) {
                            Log.i(
                                TAG,
                                "Encoder frame ignored: stale session. " +
                                        "generation=" +
                                        sessionIdentity.lifecycleGeneration +
                                        " " +
                                        "streamGeneration=" +
                                        sessionIdentity.streamGeneration
                            )
                            try {
                                currentEncoder.releaseOutputBuffer(index, false)
                            } catch (e: IllegalStateException) {
                                Log.w(TAG, "Stale buffer already released", e)
                            }
                            break
                        }

                        val isCodecConfig =
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKeyFrame =
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (
                            !isCodecConfig &&
                            !hasActiveRtspClient() &&
                            CaptureStateStore
                                .encodedFrameCount > 0L
                        ) {
                            try {
                                currentEncoder.releaseOutputBuffer(
                                    index,
                                    false
                                )
                            } catch (e: Exception) {
                                Log.w(
                                    TAG,
                                    "releaseOutputBuffer failed",
                                    e
                                )
                                break
                            }

                            if (
                                (bufferInfo.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            ) {
                                Log.i(TAG, "End of stream")
                                break
                            }
                            continue
                        }

                        val bytes = try {
                            val output = currentEncoder.getOutputBuffer(index)
                            if (output != null && bufferInfo.size > 0) {
                                output.position(bufferInfo.offset)
                                output.limit(bufferInfo.offset + bufferInfo.size)
                                ByteArray(bufferInfo.size).also { output.get(it) }
                            } else null
                        } finally {
                            currentEncoder.releaseOutputBuffer(index, false)
                        }
                        if (!isCurrentSession(sessionIdentity)) break
                        if (bytes != null) {
                            if (isCodecConfig) {
                                if (firstConfig) sessionIdentity.trace("config bytes=${bytes.size}")
                                firstConfig = false
                                server.setConfigData(bytes)
                            } else {
                                if (firstOutput) sessionIdentity.trace("video bytes=${bytes.size} empty=$emptyPolls")
                                sessionIdentity.meter.output(SystemClock.elapsedRealtime(), isKeyFrame)
                                firstOutput = false
                                if (isKeyFrame && firstKey) {
                                    firstKey = false
                                    sessionIdentity.trace("keyframe")
                                }
                                val pts90k =
                                    bufferInfo
                                        .presentationTimeUs *
                                        90L /
                                        1000L

                                server.pushAccessUnit(
                                    accessUnit = bytes,
                                    timestamp90k = pts90k,
                                    isKeyFrame = isKeyFrame,
                                    inSps = null,
                                    inPps = null
                                )

                                sessionIdentity.meter.borrowedUnits = server.borrowedUnits
                                sessionIdentity.meter.avoidedPayloadBytes = server.avoidedPayloadBytes
                                val frameNumber = synchronized(sessionIdentityLock) {
                                    if (isCurrentSession(sessionIdentity))
                                        CaptureStateStore.updateFrameStatus(sessionIdentity.streamGeneration)
                                    else 0L
                                }

                                if (frameNumber == 1L) {
                                    sessionIdentity.trace("running")
                                    Log.i(
                                        TAG,
                                        "First encoded frame received"
                                    )
                                    updateNotification(
                                        "송출 중: " +
                                            CaptureStateStore
                                                .rtspUrl
                                    )

                                    val completion =
                                        completeFirstFrame(
                                            sessionIdentity
                                        )
                                    if (completion == null) {
                                        Log.i(
                                            TAG,
                                            "First frame completion ignored: " +
                                                "stale capture session. " +
                                                "operationId=" +
                                                sessionIdentity
                                                    .operationId +
                                                " recoveryGeneration=" +
                                                sessionIdentity
                                                    .recoveryGeneration +
                                                " streamGeneration=" +
                                                sessionIdentity
                                                    .streamGeneration
                                        )
                                        break
                                    }

                                    CaptureRecoveryDiagnostics
                                        .record(
                                            context = this,
                                            event = "completed",
                                            operationId =
                                                completion
                                                    .operationId,
                                            recoveryGeneration =
                                                completion
                                                    .recoveryGeneration,
                                            streamGeneration =
                                                sessionIdentity
                                                    .streamGeneration,
                                            trigger =
                                                completion
                                                    .startReason,
                                            explicit =
                                                completion
                                                    .explicit,
                                            firstFrame = true,
                                            elapsedMs =
                                                completion
                                                    .elapsedMs
                                        )

                                    mainHandler.postDelayed({
                                        if (!isCurrentSession(sessionIdentity)) return@postDelayed
                                        requestKeyFrame(
                                            "first_frame_after_encoder_output"
                                        )
                                    }, 500L +
                                        deviceJitterMs(300L))
                                    if (!hasActiveRtspClient()) {
                                        scheduleCaptureOutputSurfaceSync(
                                            sessionIdentity,
                                            "first_frame_without_rtsp_client"
                                        )
                                    }
                                }
                            }
                        }

                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            Log.i(TAG, "End of stream")
                            break
                        }
                    }

                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFormat = currentEncoder.outputFormat

                        server.setFormat(newFormat)
                        if (firstOutput) sessionIdentity.trace("format empty=$emptyPolls")

                        Log.i(TAG, "Encoder output format changed: $newFormat")

                        mainHandler.postDelayed({
                            if (!isCurrentSession(sessionIdentity)) return@postDelayed
                            requestKeyFrame("output_format_changed")
                        }, 700L + deviceJitterMs(300L))
                    }

                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (firstOutput) emptyPolls++
                        if (firstOutput && (emptyPolls == 10 || emptyPolls == 50 || emptyPolls == 150)) {
                            sessionIdentity.trace("no_output empty=$emptyPolls attached=$captureOutputSurfaceAttached " +
                                "valid=${inputSurface?.isValid} display=${virtualDisplay?.display?.state}")
                        }
                        // 정상: 아직 출력 프레임 없음
                    }

                    else -> {
                        Log.d(TAG, "Encoder output index=$index")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "drainEncoder error", e)

            mainHandler.post {
                if (!isCurrentSession(sessionIdentity)) return@post
                stopCaptureAsync(
                    finalState = CaptureStateStore.STATE_ERROR,
                    stopProjection = true,
                    stopSelfAfter = true,
                    errorMessage = e.message ?: e.javaClass.simpleName,
                    reason = "DRAIN_ENCODER_ERROR"
                )
            }

            return
        } finally {
            sessionIdentity.trace("drain_end empty=$emptyPolls")
            mainHandler.post {
                if (!isCurrentSession(sessionIdentity)) return@post
                stopCaptureAsync(
                    finalState = CaptureStateStore.STATE_IDLE,
                    stopProjection = true,
                    stopSelfAfter = true,
                    reason = "DRAIN_ENCODER_FINALLY"
                )
            }
        }
    }

    private fun isCurrentSession(
        identity: CaptureSessionIdentity
    ): Boolean = synchronized(sessionIdentityLock) {
        CaptureOutputPolicy.ownsOutput(
            activeSessionIdentity, identity, lifecycleGeneration, identity.lifecycleGeneration,
            CaptureStateStore.streamGeneration, identity.streamGeneration, isStopping
        )
    }

    private fun completeFirstFrame(
        identity: CaptureSessionIdentity
    ): FirstFrameCompletion? = synchronized(sessionIdentityLock) {
        if (!isCurrentSession(identity)) {
            return@synchronized null
        }

        val recoveryCompletion = CaptureRecoveryManager.completeFirstFrame(
            identity.operationId,
            identity.recoveryGeneration
        )
        if (
            identity.recoveryGeneration > 0L &&
            recoveryCompletion == null
        ) {
            return@synchronized null
        }

        if (identity.operationId.isNotBlank()) {
            AgentOperationStore.complete(
                identity.operationId,
                "first_encoded_frame",
                org.json.JSONObject()
                    .put("streamGeneration", identity.streamGeneration)
                    .put("rtspUrl", CaptureStateStore.rtspUrl)
                    .put(
                        "recoveryGeneration",
                        identity.recoveryGeneration
                    )
                    .put("firstFrame", true)
            )
            CaptureStateStore.completeOperation(identity.operationId)
        }

        if (activeOperationId == identity.operationId) {
            activeOperationId = ""
        }
        if (activeRecoveryGeneration == identity.recoveryGeneration) {
            activeRecoveryGeneration = 0L
        }

        FirstFrameCompletion(
            operationId = identity.operationId,
            recoveryGeneration = identity.recoveryGeneration,
            startReason = identity.startReason,
            explicit = recoveryCompletion?.session?.explicit ?: false,
            elapsedMs = recoveryCompletion
                ?.session
                ?.let {
                    (
                            SystemClock.elapsedRealtime() -
                                    it.startedAtElapsedMs
                            ).coerceAtLeast(0L)
                } ?: 0L
        )
    }

    private fun requestKeyFrame(reason: String = "manual") {
        try {
            if (isStopping) return

            val now = SystemClock.elapsedRealtime()

            if (now - lastKeyFrameRequestAtMs < MIN_KEYFRAME_REQUEST_INTERVAL_MS) {
                Log.d(
                    TAG,
                    "IDR keyframe request skipped by throttle. reason=$reason"
                )
                return
            }

            val currentEncoder = encoder ?: return

            // 첫 프레임 전 setParameters()는 일부 Quest/Qualcomm encoder에서 실패할 수 있습니다.
            if (CaptureStateStore.encodedFrameCount <= 0L) {
                Log.d(
                    TAG,
                    "IDR keyframe request skipped before first frame. reason=$reason"
                )
                return
            }

            currentEncoder.setParameters(
                Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
            )

            lastKeyFrameRequestAtMs = now
            if (reason == "periodic_idr_jittered") activeSessionIdentity?.meter?.sent()

            Log.d(TAG, "IDR keyframe requested. reason=$reason")
        } catch (e: Exception) {
            Log.w(TAG, "requestKeyFrame ignored. reason=$reason", e)
        }
    }

    private fun deviceJitterMs(rangeMs: Long): Long {
        if (rangeMs <= 0L) return 0L

        return try {
            val androidId = Settings.Secure.getString(
                applicationContext.contentResolver,
                Settings.Secure.ANDROID_ID
            ).orEmpty()

            val seed = if (androidId.isNotBlank()) {
                androidId
            } else {
                applicationContext.packageName
            }

            val positiveHash = seed.hashCode().toLong() and 0x7FFF_FFFFL
            positiveHash % rangeMs
        } catch (_: Exception) {
            System.currentTimeMillis() % rangeMs
        }
    }

    private fun stopCaptureAsync(
        finalState: String = CaptureStateStore.STATE_IDLE,
        stopProjection: Boolean = true,
        stopSelfAfter: Boolean = false,
        errorMessage: String = "",
        reason: String = ""
    ) {
        cancelPendingStart()

        if (stopSelfAfter) {
            stopSelfWhenCleanupDone = true
        }

        if (isStopping) {
            val existing = pendingStopRequest
            if (
                existing != null &&
                finalState == CaptureStateStore.STATE_STOPPED
            ) {
                pendingStopRequest =
                    existing.copy(
                        finalState = finalState,
                        stopProjection = true,
                        errorMessage = errorMessage,
                        reason = reason
                    )
            }
            Log.i(
                TAG,
                "stopCapture merged: already stopping. reason=$reason stopSelfAfter=$stopSelfAfter"
            )
            return
        }

        val stopGeneration = bumpLifecycleGeneration()
        isStopping = true
        isCleanupInProgress = true
        ClassroomDisplay.end("capture_stop")
        pendingStopRequest =
            PendingStopRequest(
                generation = stopGeneration,
                finalState = finalState,
                stopProjection = stopProjection,
                errorMessage = errorMessage,
                reason = reason
            )

        Log.i(
            TAG,
            "Stopping capture async. finalState=$finalState, " +
                    "stopProjection=$stopProjection, stopSelfAfter=$stopSelfAfter, " +
                    "reason=$reason, generation=$stopGeneration"
        )

        stopPeriodicKeyFrameRequests()
        cancelAllDelayedKeyFrameRequests()

        synchronized(rtspClientLock) {
            connectedRtspClientIds.clear()
            activeRtspClientCount = 0
        }

        CaptureStateStore.updateRtspClientCount(0)

        serviceScope.launch(captureDispatcher) {
            cleanupCaptureResources(
                stopProjection = stopProjection
            )
            finalizeStopRequest(stopGeneration)
        }
    }

    private fun finalizeStopRequest(generation: Long) {
        mainHandler.post {
            val request = pendingStopRequest
            if (
                request == null ||
                request.generation != generation ||
                request.generation != lifecycleGeneration
            ) {
                Log.i(
                    TAG,
                    "Stop finalization skipped: stale generation. " +
                            "stopGeneration=$generation " +
                            "current=$lifecycleGeneration"
                )
                return@post
            }

            pendingStopRequest = null
            isCleanupInProgress = false

            when (request.finalState) {
                CaptureStateStore.STATE_STOPPED -> {
                    CaptureStateStore.markStopped()
                }

                CaptureStateStore.STATE_ERROR -> {
                    CaptureStateStore.setError(
                        request.errorMessage.ifBlank {
                            "capture_error"
                        }
                    )
                }

                else -> {
                    CaptureStateStore.clearToIdle()
                }
            }

            val operationId = activeOperationId
            val recoveryGeneration = activeRecoveryGeneration
            val failureMessage =
                request.errorMessage.ifBlank {
                    request.reason.ifBlank {
                        "capture_stopped"
                    }
                }
            if (
                operationId.isNotBlank() &&
                AgentOperationStore.isPending(operationId)
            ) {
                AgentOperationStore.fail(
                    operationId,
                    failureMessage,
                    retryable =
                        request.finalState !=
                            CaptureStateStore.STATE_STOPPED
                )
            }

            if (recoveryGeneration > 0L) {
                val cancelled =
                    request.finalState ==
                        CaptureStateStore.STATE_STOPPED
                val recoveryEnd = if (cancelled) {
                    CaptureRecoveryManager.cancel(
                        operationId,
                        recoveryGeneration
                    )
                } else {
                    CaptureRecoveryManager.fail(
                        operationId,
                        recoveryGeneration
                    )
                }

                if (recoveryEnd != null) {
                    CaptureRecoveryDiagnostics.record(
                        context = this@CaptureService,
                        event =
                            if (cancelled) {
                                "cancelled"
                            } else {
                                "failed"
                            },
                        operationId = operationId,
                        recoveryGeneration = recoveryGeneration,
                        trigger = activeStartReason,
                        failure = failureMessage,
                        retryAfterMs = recoveryEnd.retryAfterMs,
                        elapsedMs = (
                                SystemClock.elapsedRealtime() -
                                        recoveryEnd.session
                                            .startedAtElapsedMs
                                ).coerceAtLeast(0L)
                    )
                }
            }

            activeOperationId = ""
            activeStartReason = ""
            activeRecoveryGeneration = 0L
            activeStreamGeneration = 0
            synchronized(sessionIdentityLock) {
                activeSessionIdentity = null
            }
            isServiceAlive = false
            isStopping = false

            if (stopSelfWhenCleanupDone) {
                stopSelfWhenCleanupDone = false
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun cleanupCaptureResources(
        stopProjection: Boolean
    ) {
        val previousDrain = drainJob
        drainJob = null
        previousDrain?.cancel()
        val owner = activeSessionIdentity
        // Only the capture executor waits. A stuck codec must still be stopped.
        if (previousDrain != null && !previousDrain.isCompleted) {
            val drained = runBlocking { withTimeoutOrNull(500L) { previousDrain.join() } }
            if (drained == null) Log.w(TAG, "Drain did not finish before codec shutdown")
        }
        val server = rtspServer
        rtspServer = null

        try {
            server?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "RTSP stop error", e)
        }

        val display = virtualDisplay
        virtualDisplay = null
        captureOutputSurfaceAttached = false

        try {
            display?.release()
            if (display != null) owner?.trace("display_released")
        } catch (e: Exception) {
            Log.e(TAG, "VirtualDisplay release error", e)
        }

        val codec = encoder
        encoder = null

        try {
            codec?.stop()
            if (codec != null) owner?.trace("codec_stopped")
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec stop error", e)
        }

        try {
            codec?.release()
            if (codec != null) owner?.trace("codec_released")
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec release error", e)
        }

        val surface = inputSurface
        inputSurface = null

        try {
            surface?.release()
            if (surface != null) owner?.trace("surface_released")
        } catch (e: Exception) {
            Log.e(TAG, "Surface release error", e)
        }

        val localProjection = projection
        val localCallback = projectionCallback

        projection = null
        projectionCallback = null

        try {
            if (localCallback != null && localProjection != null) {
                localProjection.unregisterCallback(localCallback)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Projection callback unregister error", e)
        }

        if (stopProjection) {
            try {
                localProjection?.stop()
                if (localProjection != null) owner?.trace("projection_stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Projection stop error", e)
            }
        }

        Log.i(TAG, "Capture resources cleaned. stopProjection=$stopProjection " +
            "elapsed=${SystemClock.elapsedRealtime()} drainDone=${previousDrain?.isCompleted}")
    }

    private fun startAsForeground(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(NotificationManager::class.java)

            notificationManager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Stream",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MultiQuest Stream")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MultiQuest Stream")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        ClassroomDisplay.end("capture_destroy")
        cancelPendingStart()

        isStopping = true
        isCleanupInProgress = true
        pendingStopRequest = null

        stopPeriodicKeyFrameRequests()
        cancelAllDelayedKeyFrameRequests()
        synchronized(rtspClientLock) {
            connectedRtspClientIds.clear()
            activeRtspClientCount = 0
        }
        CaptureStateStore.updateRtspClientCount(0)

        isServiceAlive = false

        val operationId = activeOperationId
        val recoveryGeneration = activeRecoveryGeneration
        if (operationId.isNotBlank() && AgentOperationStore.isPending(operationId)) {
            AgentOperationStore.fail(
                operationId,
                "capture_service_destroyed",
                retryable = true
            )
        }
        if (recoveryGeneration > 0L) {
            val recoveryEnd =
                CaptureRecoveryManager.fail(
                    operationId,
                    recoveryGeneration
                )
            if (recoveryEnd != null) {
                CaptureRecoveryDiagnostics.record(
                    context = this,
                    event = "failed",
                    operationId = operationId,
                    recoveryGeneration = recoveryGeneration,
                    trigger = activeStartReason,
                    failure = "capture_service_destroyed",
                    retryAfterMs = recoveryEnd.retryAfterMs,
                    elapsedMs = (
                            SystemClock.elapsedRealtime() -
                                    recoveryEnd.session
                                        .startedAtElapsedMs
                            ).coerceAtLeast(0L)
                )
            }
        }
        activeOperationId = ""
        activeStartReason = ""
        activeRecoveryGeneration = 0L
        activeStreamGeneration = 0
        synchronized(sessionIdentityLock) {
            activeSessionIdentity = null
        }

        serviceScope.cancel()

        captureExecutor.execute {
            try {
                cleanupCaptureResources(stopProjection = true)
            } finally {
                mainHandler.post {
                    if (!isServiceAlive) isCleanupInProgress = false
                }
            }
        }
        captureDispatcher.close()

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}