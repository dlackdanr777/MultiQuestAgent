package tdg.oculuswirelessadb.agent

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import tdg.oculuswirelessadb.BuildConfig

internal data class KeepAliveLockSnapshot(
    val valid: Boolean,
    val sampledAtElapsedMs: Long,
    val sampleAgeMs: Long,
    val enabled: Boolean,
    val cpuWakeLockHeld: Boolean,
    val wifiLockHeld: Boolean,
    val idleMode: String,
    val idleTransitions: Long,
    val idleRestores: Long
)

object KeepAliveController {

    private const val TAG = "MQ-KeepAlive"

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    var isCpuWakeLockHeld: Boolean = false
        private set

    @Volatile
    var isWifiLockHeld: Boolean = false
        private set

    private var cpuWakeLockStateValid = true
    private var wifiLockStateValid = true
    private var lastLockSampleAtElapsedMs = -1L
    private val stoppedPolicy = StoppedLockPolicy()
    @Volatile
    private var idleMode = StoppedLockPolicy.KEEP

    internal fun needsIdleRestore(): Boolean = idleMode != StoppedLockPolicy.KEEP
    private var idleTransitions = 0L
    private var idleRestores = 0L

    internal fun pinForIntent(context: Context) {
        val generation = AutoCapturePauseStore.mutationGeneration()
        synchronized(this) {
            stoppedPolicy.pin(generation)
            acquire(context)
        }
    }

    @Synchronized
    internal fun restoreAfterIdle(context: Context) {
        stoppedPolicy.reset()
        if (idleMode != StoppedLockPolicy.KEEP) acquire(context)
    }

    // Evaluated only from the Agent main thread. No receiver, timer or network poll added.
    @Synchronized
    internal fun reconcileStopped(
        context: Context, generation: Long, manual: Boolean, stopped: Boolean, clients: Int,
        alive: Boolean, cleanup: Boolean, interactive: Boolean, idle: Boolean, launchProtected: Boolean
    ) {
        val mode = stoppedPolicy.decide(
            SystemClock.elapsedRealtime(), generation, BuildConfig.MQ_POWER,
            manual,
            stopped, clients, alive, cleanup, interactive, idle, launchProtected
        )
        if (mode == StoppedLockPolicy.KEEP) {
            restoreAfterIdle(context)
            return
        }
        if (idleMode == mode || !isWifiLockHeld || !isCpuWakeLockHeld ||
            !wifiLockStateValid || !cpuWakeLockStateValid) return
        try {
            // Keep references for recovery even if a platform release throws.
            idleMode = mode
            wifiLock?.let { if (it.isHeld) it.release() }
            if (mode == StoppedLockPolicy.BOTH) {
                cpuWakeLock?.let { if (it.isHeld) it.release() }
            }
            val actual = sample()
            if (!actual.valid || actual.wifiLockHeld ||
                actual.cpuWakeLockHeld != (mode == StoppedLockPolicy.WIFI)) {
                acquire(context)
                return
            }
            idleTransitions++
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Manual stop lock transition failed", failure)
            acquire(context)
        }
    }

    /**
     * 화면을 강제로 켜는 기능이 아니라 CPU와 Wi-Fi 연결을 유지합니다.
     */
    @Synchronized
    @SuppressLint("WakelockTimeout")
    fun acquire(context: Context) {
        val hadBoth = isCpuWakeLockHeld && isWifiLockHeld
        stoppedPolicy.reset()
        val appContext = context.applicationContext

        acquireCpuWakeLock(appContext)
        acquireWifiLock(appContext)

        isEnabled =
            isCpuWakeLockHeld ||
                    isWifiLockHeld
        recordLockSample()

        if (idleMode != StoppedLockPolicy.KEEP && isCpuWakeLockHeld && isWifiLockHeld) {
            idleRestores++
            idleMode = StoppedLockPolicy.KEEP
        }
        if (!hadBoth || !isCpuWakeLockHeld || !isWifiLockHeld || BuildConfig.MQ_POWER == "reference") Log.i(
            TAG,
            "KeepAlive acquired. " +
                    "cpu=$isCpuWakeLockHeld wifi=$isWifiLockHeld"
        )
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireCpuWakeLock(context: Context) {
        try {
            if (cpuWakeLock?.isHeld == true) {
                isCpuWakeLockHeld = true
                cpuWakeLockStateValid = true
                return
            }

            val powerManager =
                context.getSystemService(
                    Context.POWER_SERVICE
                ) as PowerManager

            cpuWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MultiQuest:CpuKeepAlive"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }

            isCpuWakeLockHeld =
                cpuWakeLock?.isHeld == true
            cpuWakeLockStateValid = true
        } catch (e: Exception) {
            cpuWakeLock = null
            isCpuWakeLockHeld = false
            cpuWakeLockStateValid = false
            Log.e(TAG, "CPU wake lock acquire failed", e)
        }
    }

    private fun acquireWifiLock(context: Context) {
        try {
            if (wifiLock?.isHeld == true) {
                isWifiLockHeld = true
                wifiLockStateValid = true
                return
            }

            val wifiManager =
                context.getSystemService(
                    Context.WIFI_SERVICE
                ) as WifiManager

            val wifiMode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }

            wifiLock = wifiManager.createWifiLock(
                wifiMode,
                "MultiQuest:WifiKeepAlive"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }

            isWifiLockHeld =
                wifiLock?.isHeld == true
            wifiLockStateValid = true
        } catch (e: Exception) {
            wifiLock = null
            isWifiLockHeld = false
            wifiLockStateValid = false
            Log.e(TAG, "Wi-Fi lock acquire failed", e)
        }
    }

    @Synchronized
    fun release() {
        stoppedPolicy.clear()
        idleMode = StoppedLockPolicy.KEEP
        try {
            cpuWakeLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                }
            }
            cpuWakeLockStateValid = true
        } catch (e: Exception) {
            cpuWakeLockStateValid = false
            Log.e(TAG, "CPU wake lock release failed", e)
        } finally {
            cpuWakeLock = null
            isCpuWakeLockHeld = false
        }

        try {
            wifiLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                }
            }
            wifiLockStateValid = true
        } catch (e: Exception) {
            wifiLockStateValid = false
            Log.e(TAG, "Wi-Fi lock release failed", e)
        } finally {
            wifiLock = null
            isWifiLockHeld = false
        }

        isEnabled = false
        recordLockSample()
        Log.i(TAG, "KeepAlive released")
    }

    @Synchronized
    internal fun sample(): KeepAliveLockSnapshot {
        if (cpuWakeLockStateValid) {
            try {
                isCpuWakeLockHeld =
                    cpuWakeLock?.isHeld == true
            } catch (e: Exception) {
                isCpuWakeLockHeld = false
                cpuWakeLockStateValid = false
                Log.w(TAG, "CPU wake lock sample failed", e)
            }
        } else {
            isCpuWakeLockHeld = false
        }

        if (wifiLockStateValid) {
            try {
                isWifiLockHeld =
                    wifiLock?.isHeld == true
            } catch (e: Exception) {
                isWifiLockHeld = false
                wifiLockStateValid = false
                Log.w(TAG, "Wi-Fi lock sample failed", e)
            }
        } else {
            isWifiLockHeld = false
        }

        isEnabled =
            isCpuWakeLockHeld ||
                isWifiLockHeld
        recordLockSample()

        val now = SystemClock.elapsedRealtime()
        return KeepAliveLockSnapshot(
            valid =
                cpuWakeLockStateValid &&
                    wifiLockStateValid,
            sampledAtElapsedMs =
                lastLockSampleAtElapsedMs,
            sampleAgeMs =
                if (lastLockSampleAtElapsedMs < 0L) {
                    -1L
                } else {
                    (
                        now -
                            lastLockSampleAtElapsedMs
                    ).coerceAtLeast(0L)
                },
            enabled = isEnabled,
            cpuWakeLockHeld = isCpuWakeLockHeld,
            wifiLockHeld = isWifiLockHeld,
            idleMode = when (idleMode) {
                StoppedLockPolicy.WIFI -> "wifi_released"
                StoppedLockPolicy.BOTH -> "both_released"
                else -> "normal"
            },
            idleTransitions = idleTransitions,
            idleRestores = idleRestores
        )
    }

    private fun recordLockSample() {
        lastLockSampleAtElapsedMs =
            SystemClock.elapsedRealtime()
    }
}