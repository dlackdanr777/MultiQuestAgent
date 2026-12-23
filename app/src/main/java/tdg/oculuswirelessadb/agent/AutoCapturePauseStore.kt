package tdg.oculuswirelessadb.agent

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal data class AutoCapturePauseStatusSnapshot(
    val paused: Boolean,
    val indefinite: Boolean,
    val reason: String,
    val captureIntentSessionId: String,
    val captureIntentRevision: Long,
    val pauseUntilMs: Long,
    val remainingMs: Long
)

object AutoCapturePauseStore {

    private const val TAG = "MQ-AutoPause"
    private const val PREFS = "multiquest_auto_capture_pause"

    private const val KEY_PAUSE_UNTIL = "pauseUntilMs"
    private const val KEY_REASON = "reason"
    private val captureIntentSessionId =
        UUID.randomUUID().toString()
    private val captureMutationGeneration = AtomicLong(0L)

    @Synchronized
    fun pause(
        context: Context,
        durationMs: Long,
        reason: String
    ) {
        if (durationMs <= 0L) {
            resume(context)
            return
        }

        val now = System.currentTimeMillis()
        val requestedUntilMs =
            if (now > Long.MAX_VALUE - durationMs) {
                Long.MAX_VALUE
            } else {
                now + durationMs
            }

        val prefs =
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val currentUntilMs =
            prefs.getLong(KEY_PAUSE_UNTIL, 0L)
        val activeCurrentUntilMs =
            if (
                currentUntilMs == Long.MAX_VALUE ||
                currentUntilMs > now
            ) {
                currentUntilMs
            } else {
                0L
            }
        val pauseUntilMs =
            AutoCapturePausePolicy.mergePauseUntil(
                activeCurrentUntilMs,
                requestedUntilMs
            )
        val editor = prefs
            .edit()
            .putLong(KEY_PAUSE_UNTIL, pauseUntilMs)
        if (pauseUntilMs == requestedUntilMs &&
            activeCurrentUntilMs != Long.MAX_VALUE
        ) {
            editor.putString(KEY_REASON, reason)
        }
        editor.apply()
        captureMutationGeneration.incrementAndGet()

        Log.w(
            TAG,
            "Auto capture paused. " +
                    "reason=$reason until=$pauseUntilMs durationMs=$durationMs"
        )
    }

    /**
     * 앱 종료 후 AgentService가 권한 UI를 자동으로 다시 띄우지 않게 합니다.
     * 다음 StoryWing 실행 또는 Agent MainActivity 직접 오픈 시 resume() 됩니다.
     */
    @Synchronized
    fun pauseIndefinitely(
        context: Context,
        reason: String,
        afterPause: (Long) -> Unit = {}
    ): Long {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_PAUSE_UNTIL, Long.MAX_VALUE)
            .putString(KEY_REASON, reason)
            .apply()
        captureMutationGeneration.incrementAndGet()

        Log.w(
            TAG,
            "Auto capture paused indefinitely. reason=$reason"
        )
        val generation = captureMutationGeneration.get()
        afterPause(generation)
        return generation
    }

    @Synchronized
    fun resume(context: Context) {
        resumeLocked(context)
    }

    @Synchronized
    fun resumeIfMutationCurrent(
        context: Context,
        expectedGeneration: Long
    ): Long? {
        if (captureMutationGeneration.get() != expectedGeneration) {
            return null
        }

        resumeLocked(context)
        return captureMutationGeneration.get()
    }

    @Synchronized
    fun runIfMutationCurrent(
        expectedGeneration: Long,
        action: () -> Unit
    ): Boolean {
        if (captureMutationGeneration.get() != expectedGeneration) {
            return false
        }

        action()
        return true
    }

    private fun resumeLocked(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PAUSE_UNTIL)
            .remove(KEY_REASON)
            .apply()

        captureMutationGeneration.incrementAndGet()
        Log.i(TAG, "Auto capture resumed")
    }

    fun isPaused(context: Context): Boolean {
        val until = pauseUntilMs(context)
        return until == Long.MAX_VALUE ||
                until > System.currentTimeMillis()
    }

    fun isPausedIndefinitely(context: Context): Boolean {
        return pauseUntilMs(context) == Long.MAX_VALUE
    }

    @Synchronized
    fun isExplicitlyStopped(context: Context): Boolean {
        return isExplicitlyStoppedLocked(context)
    }

    @Synchronized
    internal fun captureRequestSnapshot(
        context: Context
    ): CaptureRequestPauseSnapshot {
        return CaptureRequestPauseSnapshot(
            pauseGeneration =
                captureMutationGeneration.get(),
            captureIntentSessionId =
                captureIntentSessionId,
            explicitlyStopped =
                isExplicitlyStoppedLocked(context)
        )
    }

    private fun isExplicitlyStoppedLocked(
        context: Context
    ): Boolean {
        if (!isPausedIndefinitely(context)) {
            return false
        }
        val reason = reason(context).uppercase()
        return reason.contains("MANUAL_STOP") ||
            reason.contains("APP_STOP") ||
            reason.contains("STOP_ALL") ||
            reason.contains("UI_DISABLED")
    }

    @Synchronized
    fun mutationGeneration(): Long =
        captureMutationGeneration.get()

    @Synchronized
    fun isMutationCurrent(expectedGeneration: Long): Boolean {
        return captureMutationGeneration.get() ==
                expectedGeneration
    }

    fun pauseUntilMs(context: Context): Long {
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_PAUSE_UNTIL, 0L)
    }

    fun reason(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_REASON, "")
            .orEmpty()
    }

    fun remainingMs(context: Context): Long {
        val until = pauseUntilMs(context)

        if (until == Long.MAX_VALUE) {
            return Long.MAX_VALUE
        }

        return (
                until -
                        System.currentTimeMillis()
                ).coerceAtLeast(0L)
    }

    @Synchronized
    fun toJson(context: Context): JSONObject {
        val prefs =
            context.applicationContext
                .getSharedPreferences(
                    PREFS,
                    Context.MODE_PRIVATE
                )
        val snapshot =
            AutoCapturePausePolicy.createStatusSnapshot(
                pauseUntilMs =
                    prefs.getLong(KEY_PAUSE_UNTIL, 0L),
                reason =
                    prefs.getString(
                        KEY_REASON,
                        ""
                    ).orEmpty(),
                captureIntentSessionId =
                    captureIntentSessionId,
                captureIntentRevision =
                    captureMutationGeneration.get(),
                nowMs =
                    System.currentTimeMillis()
            )

        return JSONObject()
            .put("paused", snapshot.paused)
            .put("indefinite", snapshot.indefinite)
            .put("reason", snapshot.reason)
            .put(
                "captureIntentSessionId",
                snapshot.captureIntentSessionId
            )
            .put(
                "captureIntentRevision",
                snapshot.captureIntentRevision
            )
            .put(
                "pauseUntilMs",
                snapshot.pauseUntilMs
            )
            .put(
                "remainingMs",
                snapshot.remainingMs
            )
    }
}

internal object AutoCapturePausePolicy {
    fun createStatusSnapshot(
        pauseUntilMs: Long,
        reason: String,
        captureIntentSessionId: String,
        captureIntentRevision: Long,
        nowMs: Long
    ): AutoCapturePauseStatusSnapshot {
        val indefinite =
            pauseUntilMs == Long.MAX_VALUE
        val paused =
            indefinite ||
                    pauseUntilMs > nowMs
        return AutoCapturePauseStatusSnapshot(
            paused = paused,
            indefinite = indefinite,
            reason = reason,
            captureIntentSessionId =
                captureIntentSessionId,
            captureIntentRevision =
                captureIntentRevision,
            pauseUntilMs = pauseUntilMs,
            remainingMs =
                if (indefinite) {
                    Long.MAX_VALUE
                } else {
                    (pauseUntilMs - nowMs)
                        .coerceAtLeast(0L)
                }
        )
    }

    fun mergePauseUntil(
        currentPauseUntilMs: Long,
        requestedPauseUntilMs: Long
    ): Long {
        return maxOf(
            currentPauseUntilMs,
            requestedPauseUntilMs
        )
    }

    fun shouldResumeForLifecycle(
        hasExplicitCaptureRequest: Boolean
    ): Boolean = hasExplicitCaptureRequest
}