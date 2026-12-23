package tdg.oculuswirelessadb.agent

import android.content.Context
import android.os.Build
import android.os.PowerManager
import tdg.oculuswirelessadb.capture.CaptureService
import tdg.oculuswirelessadb.capture.CaptureStateStore

internal object CaptureRecoveryDiagnostics {
    private const val TAG = "MQ-Recovery"

    fun record(
        context: Context,
        event: String,
        operationId: String = "",
        recoveryGeneration: Long = 0L,
        streamGeneration: Int = CaptureStateStore.streamGeneration,
        trigger: String = "",
        explicit: Boolean = false,
        requestOrigin: String = "",
        firstFrame: Boolean = false,
        failure: String = "",
        retryAfterMs: Long = 0L,
        elapsedMs: Long = 0L,
        detail: String = ""
    ) {
        val snapshot = CaptureStateStore.snapshot()
        val power = powerState(context)

        AgentLog.i(
            TAG,
            "event=${safe(event)} " +
                    "device=${StableDeviceId.get(context.applicationContext)} " +
                    "operation=${safe(operationId)} " +
                    "recoveryGeneration=$recoveryGeneration " +
                    "streamGeneration=$streamGeneration " +
                    "trigger=${safe(trigger)} " +
                    "explicit=$explicit " +
                    "requestOrigin=${safe(requestOrigin)} " +
                    "interactive=${power.first} idle=${power.second} " +
                    "captureState=${safe(snapshot.state)} " +
                    "cleanup=${CaptureService.isCleanupInProgress} " +
                    "frames=${snapshot.encodedFrameCount} " +
                    "frameAgeMs=${snapshot.frameAgeMs} " +
                    "firstFrame=$firstFrame " +
                    "failure=${safe(failure)} " +
                    "retryAfterMs=$retryAfterMs elapsedMs=$elapsedMs " +
                    "detail=${safe(detail)}"
        )
    }

    private fun powerState(context: Context): Pair<Boolean, Boolean> {
        return try {
            val manager =
                context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val idle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    manager.isDeviceIdleMode
            manager.isInteractive to idle
        } catch (_: Exception) {
            false to false
        }
    }

    private fun safe(value: String): String {
        return value
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
            .take(120)
    }
}
