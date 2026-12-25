package tdg.oculuswirelessadb.capture

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import tdg.oculuswirelessadb.BuildConfig
import tdg.oculuswirelessadb.agent.AgentManagementState
import tdg.oculuswirelessadb.agent.AutoCapturePauseStore

/** Advisory idle prevention only. Never wakes a headset or changes Meta proximity settings. */
@Suppress("DEPRECATION")
internal object ClassroomDisplay {
    @Volatile var agentActive = false
    private val policy = ClassroomPolicy()
    private var lock: PowerManager.WakeLock? = null
    private var state = "waiting"
    private var deadline = 0L
    private var lastScreenOff = 0L
    private var failedAt = -1L

    @Synchronized
    fun end(reason: String) {
        policy.clear()
        if (reason == "screen_off") lastScreenOff = SystemClock.elapsedRealtime()
        state = reason
        deadline = 0L
        try {
            lock?.let { if (it.isHeld) it.release() }
            lock = null
        } catch (e: RuntimeException) {
            state = "release_failed"
            Log.w("MQ-Display", "Release failed, OS timeout remains", e)
        }
    }

    @Synchronized
    fun tick(context: Context) {
        try {
            val enabled = agentActive && BuildConfig.MQ_POWER == "balanced" &&
                (BuildConfig.MQ_CLASSROOM == "auto" || BuildConfig.MQ_CLASSROOM == "display")
            if (!enabled) return end("disabled")
            val snap = CaptureStateStore.snapshot()
            if (snap.state != CaptureStateStore.STATE_RUNNING || !CaptureService.isServiceAlive ||
                CaptureService.isCleanupInProgress || AutoCapturePauseStore.isPaused(context)) {
                return end("inactive")
            }
            val pm = context.getSystemService(PowerManager::class.java) ?: return end("unavailable")
            if (!pm.isInteractive || pm.isDeviceIdleMode) return end("screen_off")
            val now = SystemClock.elapsedRealtime()
            if (failedAt >= 0 && now - failedAt < 60000L) return
            val m = AgentManagementState.snapshot(now)
            val sent = CaptureService.lastSent(snap.streamGeneration)
            val ttl = policy.sample(now, snap.streamGeneration, true,
                m.managerConnected && sent > lastScreenOff && m.lastManagerRequestAtElapsedMs > lastScreenOff,
                m.lastManagerRequestAtElapsedMs, snap.rtspClientCount, sent, lock?.isHeld == true)
            if (ttl == 0L) return end("waiting")
            if (ttl < 0L) {
                state = "grace"
                return
            }
            if (!pm.isWakeLockLevelSupported(PowerManager.SCREEN_DIM_WAKE_LOCK)) return end("unsupported")
            val lease = lock ?: pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "MultiQuest:Display")
                .apply { setReferenceCounted(false) }.also { lock = it }
            if (!pm.isInteractive || snap.streamGeneration != CaptureStateStore.streamGeneration ||
                CaptureService.isCleanupInProgress || AutoCapturePauseStore.isPaused(context)) {
                return end("interrupted")
            }
            val remaining = ttl - (SystemClock.elapsedRealtime() - now)
            if (remaining <= 0L) return end("expired")
            lease.acquire(remaining)
            deadline = now + ttl
            state = "requested"
        } catch (e: RuntimeException) {
            failedAt = SystemClock.elapsedRealtime()
            end("unavailable")
            Log.w("MQ-Display", "Optional display hold unavailable", e)
        }
    }

    @Synchronized
    fun status(): JSONObject {
        val left = maxOf(0L, deadline - SystemClock.elapsedRealtime())
        val held = lock?.isHeld == true
        return JSONObject().put("profile", BuildConfig.MQ_CLASSROOM)
            .put("state", if (deadline > 0 && (!held || left == 0L)) "expired" else state)
            .put("held", held).put("remainingMs", if (held) left else 0L)
            .put("proximityControl", "not_controlled")
    }
}
