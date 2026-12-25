package tdg.oculuswirelessadb.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import tdg.oculuswirelessadb.capture.CaptureService
import tdg.oculuswirelessadb.capture.CaptureStateStore
import java.net.Inet4Address

object AgentStatus {

    private const val TAG = "MQ-STATUS"
    private const val AGENT_VERSION = "rtsp-agent-1.7.1-stable-session-r2"
    private const val BATTERY_CACHE_MS = 3_000L
    private const val THERMAL_CACHE_MS = 10_000L
    private const val STATUS_LOG_INTERVAL_MS = 10_000L

    private data class BatterySnapshot(
        val level: Int,
        val charging: Boolean,
        val chargingStatus: String,
        val temperatureTenthsC: Int,
        val externalPower: Boolean? = null,
        val valid: Boolean,
        val sampledAtElapsedMs: Long
    )

    private data class PowerSnapshot(
        val interactive: Boolean,
        val deviceIdle: Boolean,
        val valid: Boolean,
        val sampledAtElapsedMs: Long
    )

    private data class ThermalSnapshot(
        val status: Int,
        val statusName: String,
        val headroom: Float
    )

    private val cacheLock = Any()
    private val batterySampleHistory =
        BatterySampleHistory()

    private var batteryCachedAtElapsedMs = -1L
    private var cachedBattery = BatterySnapshot(
        level = -1,
        charging = false,
        chargingStatus = "Unknown",
        temperatureTenthsC = -1,
        valid = false,
        sampledAtElapsedMs = -1L
    )

    private var thermalCachedAtElapsedMs = 0L
    private var cachedThermal = ThermalSnapshot(
        status = -1,
        statusName = "UNAVAILABLE",
        headroom = Float.NaN
    )

    private var lastStatusLogAtElapsedMs = 0L

    fun deviceId(context: Context): String {
        return StableDeviceId.get(context)
    }

    fun currentIpv4(context: Context): String? {
        return try {
            AgentManagementState.currentIpv4OrNull()
                ?.let { return it }

            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE)
                        as ConnectivityManager

            connectivityManager.allNetworks
                .asSequence()
                .mapNotNull { network ->
                    currentIpv4(context, network)
                }
                .firstOrNull()
        } catch (e: Exception) {
            Log.e(TAG, "currentIpv4 failed", e)
            null
        }
    }

    fun currentIpv4(
        context: Context,
        network: Network
    ): String? {
        return try {
            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
            val capabilities =
                connectivityManager.getNetworkCapabilities(network)
                    ?: return null
            if (
                !capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI
                )
            ) {
                return null
            }

            val linkProperties =
                connectivityManager.getLinkProperties(network)
                    ?: return null

            linkProperties.linkAddresses
                .map { it.address }
                .filterIsInstance<Inet4Address>()
                .firstOrNull {
                    !it.isLoopbackAddress &&
                        !it.isLinkLocalAddress &&
                        !it.isAnyLocalAddress
                }
                ?.hostAddress
        } catch (e: Exception) {
            Log.e(TAG, "currentIpv4(network) failed", e)
            null
        }
    }

    fun statusJson(
        context: Context,
        statusPort: Int,
        rtspPort: Int
    ): String {
        val appContext = context.applicationContext
        val deviceIdentity = StableDeviceId.snapshot(appContext)
        val deviceId = deviceIdentity.deviceId

        val nameIdentity = AgentNameStore.getIdentity(appContext)
        val deviceName = nameIdentity.name.ifBlank {
            "Quest3_${deviceId.take(4).ifBlank { "UNAVAILABLE" }}"
        }
        val deviceNameSource = if (nameIdentity.isCustom) {
            "custom"
        } else {
            "generated"
        }

        val management = AgentManagementState.snapshot()
        val ip = management.currentIpv4.ifBlank { "0.0.0.0" }
        val capture = CaptureStateStore.snapshot()
        val battery = batterySnapshot(appContext)
        val thermal = thermalSnapshot(appContext)
        val power = powerSnapshot(appContext)
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val powerEvents =
            AgentPowerEventStore.snapshot(nowElapsedMs)
        val keepAlive = KeepAliveController.sample()
        val batterySamples =
            batterySampleHistory.snapshot()
        val batteryTrend =
            BatteryTrendPolicy.evaluate(batterySamples)

        val rtspUrl =
            AgentRtspEndpointPolicy.currentUrl(
                ipv4 = ip,
                rtspPort = rtspPort,
                streamGeneration =
                    capture.streamGeneration
            )

        val temperatureC = if (battery.temperatureTenthsC >= 0) {
            battery.temperatureTenthsC / 10.0
        } else {
            -1.0
        }

        val json = JSONObject()
            .put("ok", true)
            .put("apiVersion", AgentHttpContract.API_VERSION)
            .put(
                "commandTargetValidationSupported",
                true
            )

            .put("deviceName", deviceName)
            .put("deviceNameSource", deviceNameSource)
            .put("deviceNameUpdatedAtMs", nameIdentity.updatedAtMs)
            .put("deviceNameRevision", nameIdentity.revision)
            .put(
                "deviceNameExplicitlyCleared",
                nameIdentity.explicitlyCleared
            )
            .put("deviceNameChangeReason", nameIdentity.changeReason)
            .put("deviceId", deviceId)
            .put("deviceIdAvailable", deviceIdentity.available)
            .put("deviceIdState", deviceIdentity.state)
            .put("deviceIdReason", deviceIdentity.reason)
            .put("model", Build.MODEL ?: "")
            .put("serial", getSerial())
            .put("ip", ip)
            .put("statusPort", statusPort)

            .put("rtspPort", rtspPort)
            .put("rtspUrl", rtspUrl)

            .put("battery", battery.level)
            .put("externalPower", battery.externalPower ?: JSONObject.NULL)
            .put("isCharging", battery.charging)
            .put("chargingStatus", battery.chargingStatus)
            .put("temperature", battery.temperatureTenthsC)
            .put("batteryTemperatureC", temperatureC)
            .put("batterySampleValid", battery.valid)
            .put(
                "batterySampleAtElapsedMs",
                battery.sampledAtElapsedMs
            )
            .put(
                "batterySampleAgeMs",
                sampleAgeMs(
                    nowElapsedMs,
                    battery.sampledAtElapsedMs
                )
            )
            .put(
                "batteryTrend",
                batteryTrendJson(
                    batterySamples.size,
                    batteryTrend
                )
            )

            .put("interactive", power.interactive)
            .put("deviceIdle", power.deviceIdle)
            .put("powerSampleValid", power.valid)
            .put(
                "powerSampleAtElapsedMs",
                power.sampledAtElapsedMs
            )
            .put(
                "powerSampleAgeMs",
                sampleAgeMs(
                    nowElapsedMs,
                    power.sampledAtElapsedMs
                )
            )
            .put(
                "lastScreenEvent",
                powerEvents.lastScreenEvent.event
            )
            .put(
                "lastScreenEventAtElapsedMs",
                powerEvents.lastScreenEvent.atElapsedMs
            )
            .put(
                "lastScreenEventAgeMs",
                powerEvents.lastScreenEvent.ageMs
            )
            .put(
                "lastDeviceIdleEvent",
                powerEvents.lastDeviceIdleEvent.event
            )
            .put(
                "lastDeviceIdleEventAtElapsedMs",
                powerEvents.lastDeviceIdleEvent.atElapsedMs
            )
            .put(
                "lastDeviceIdleEventAgeMs",
                powerEvents.lastDeviceIdleEvent.ageMs
            )
            .put(
                "lastPowerEvent",
                powerEvents.lastPowerEvent.event
            )
            .put(
                "lastPowerEventAtElapsedMs",
                powerEvents.lastPowerEvent.atElapsedMs
            )
            .put(
                "lastPowerEventAgeMs",
                powerEvents.lastPowerEvent.ageMs
            )
            .put(
                "lastScreenPowerEvent",
                powerEvents.lastScreenPowerEvent.event
            )
            .put(
                "lastScreenPowerEventAtElapsedMs",
                powerEvents.lastScreenPowerEvent.atElapsedMs
            )
            .put(
                "lastScreenPowerEventAgeMs",
                powerEvents.lastScreenPowerEvent.ageMs
            )
            .put("deviceUptimeMs", SystemClock.elapsedRealtime())
            .put("managementServerReady", management.httpState == AgentManagementState.HTTP_READY)
            .put("managementServerState", management.httpState)
            .put("managementServerRetryCount", management.retryCount)
            .put("managementServerError", management.lastError)
            .put("managementNetworkAvailable", management.networkAvailable)
            .put("managementIpv4", management.currentIpv4)
            .put(
                "managementNetworkRevision",
                management.networkRevision
            )
            .put("managerConnected", management.managerConnected)
            .put(
                "lastManagerRequestAtElapsedMs",
                management.lastManagerRequestAtElapsedMs
            )

            .put("thermalStatus", thermal.status)
            .put("thermalStatusName", thermal.statusName)
            .put(
                "thermalHeadroom",
                if (thermal.headroom.isNaN()) JSONObject.NULL else thermal.headroom.toDouble()
            )

            .put("androidVersion", Build.VERSION.RELEASE ?: "")
            .put("buildNumber", Build.DISPLAY ?: "")
            .put("agentVersion", AGENT_VERSION)

            .put("classroomDisplay", tdg.oculuswirelessadb.capture.ClassroomDisplay.status())
            .put("streamState", capture.state)
            .put("streamGeneration", capture.streamGeneration)
            .put("encodedFrameCount", capture.encodedFrameCount)
            .put("encoderCadence",
                if (capture.state == CaptureStateStore.STATE_RUNNING)
                    CaptureService.cadenceStatus(capture.streamGeneration) ?: JSONObject.NULL
                else JSONObject.NULL)
            .put("lastFrameAtMs", capture.lastFrameAtMs)
            .put("frameAgeMs", capture.frameAgeMs)
            .put(
                "staticFrameReplayAgeMs",
                capture.staticFrameReplayAgeMs
            )
            .put("stateDurationMs", capture.stateDurationMs)
            .put("rtspClientCount", capture.rtspClientCount)

            .put("streamWidth", capture.width)
            .put("streamHeight", capture.height)
            .put("streamFps", capture.fps)
            .put("streamBitrate", capture.bitrate)

            .put("captureServiceAlive", CaptureService.isServiceAlive)
            .put("captureCleanupInProgress", CaptureService.isCleanupInProgress)
            .put("activeCaptureOperationId", capture.activeOperationId)
            .put("lastCaptureError", capture.lastErrorMessage)
            .put("captureRecovery", CaptureRecoveryManager.statusJson())
            .put("autoCapturePause", AutoCapturePauseStore.toJson(appContext))

            .put("keepAliveEnabled", keepAlive.enabled)
            .put("agentPowerProfile", tdg.oculuswirelessadb.BuildConfig.MQ_POWER)
            .put("keepAliveIdleMode", keepAlive.idleMode)
            .put("keepAliveIdleTransitions", keepAlive.idleTransitions)
            .put("keepAliveIdleRestores", keepAlive.idleRestores)
            .put(
                "keepAliveSampleValid",
                keepAlive.valid
            )
            .put(
                "keepAliveSampleAtElapsedMs",
                keepAlive.sampledAtElapsedMs
            )
            .put(
                "keepAliveSampleAgeMs",
                keepAlive.sampleAgeMs
            )
            .put(
                "cpuWakeLockHeld",
                keepAlive.cpuWakeLockHeld
            )
            .put(
                "wifiLockHeld",
                keepAlive.wifiLockHeld
            )

            .put("appLaunchGuard", AppLaunchGuard.toJson())
            .put("lastApp", LastLaunchedAppStore.toDebugJson(appContext))
            .apply {
                val lesson = LessonBatterySession.current()
                val last = optJSONObject("lastApp")
                if (last != null && last.optBoolean("appOpen")) {
                    val pkg = last.optString("packageName")
                    PerfPackage.info(appContext, pkg)?.let { put("perfPackage", it) }
                }
                if (lesson != null && last != null && last.optBoolean("appOpen") &&
                    lesson.name == last.optString("packageName")) {
                    put("lessonActiveSinceMs", lesson.start)
                }
            }
            .put("latestOperation", AgentOperationStore.latestJson())
            .put("timestamp", System.currentTimeMillis())

        logStatusSample(
            deviceName = deviceName,
            capture = capture,
            thermal = thermal,
            temperatureC = temperatureC
        )

        return AgentHttpContract.verifyStatus(json).toString()
    }

    private fun batterySnapshot(context: Context): BatterySnapshot {
        val now = SystemClock.elapsedRealtime()

        synchronized(cacheLock) {
            if (
                batteryCachedAtElapsedMs >= 0L &&
                now - batteryCachedAtElapsedMs < BATTERY_CACHE_MS
            ) {
                return cachedBattery
            }
        }

        val snapshot = try {
            val intent = context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )

            if (intent == null) {
                BatterySnapshot(
                    level = -1,
                    charging = false,
                    chargingStatus = "Unknown",
                    temperatureTenthsC = -1,
                    valid = false,
                    sampledAtElapsedMs = now
                )
            } else {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                val percentage = if (level >= 0 && scale > 0) {
                    (level * 100f / scale).toInt()
                } else {
                    -1
                }

                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)

                val chargingStatus = when (status) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                    BatteryManager.BATTERY_STATUS_FULL -> "Full"
                    BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
                    else -> "Unknown"
                }

                val charging =
                    status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL ||
                            plugged == BatteryManager.BATTERY_PLUGGED_AC ||
                            plugged == BatteryManager.BATTERY_PLUGGED_USB ||
                            plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS

                BatterySnapshot(
                    externalPower = if (intent.hasExtra(BatteryManager.EXTRA_PLUGGED) && plugged >= 0) plugged != 0 else null,
                    level = percentage,
                    charging = charging,
                    chargingStatus = chargingStatus,
                    temperatureTenthsC = intent.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE,
                        -1
                    ),
                    valid = percentage in 0..100,
                    sampledAtElapsedMs = now
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "batterySnapshot failed", e)
            BatterySnapshot(
                level = -1,
                charging = false,
                chargingStatus = "Unknown",
                temperatureTenthsC = -1,
                valid = false,
                sampledAtElapsedMs = now
            )
        }

        synchronized(cacheLock) {
            cachedBattery = snapshot
            batteryCachedAtElapsedMs = now
        }

        if (snapshot.valid) {
            batterySampleHistory.add(
                BatterySample(
                    sampledAtElapsedMs =
                        snapshot.sampledAtElapsedMs,
                    level = snapshot.level,
                    charging = snapshot.charging,
                    chargingStatus =
                        snapshot.chargingStatus
                )
            )
        }

        return snapshot
    }

    private fun thermalSnapshot(context: Context): ThermalSnapshot {
        val now = SystemClock.elapsedRealtime()

        synchronized(cacheLock) {
            if (now - thermalCachedAtElapsedMs < THERMAL_CACHE_MS) {
                return cachedThermal
            }
        }

        val snapshot = try {
            val powerManager =
                context.getSystemService(Context.POWER_SERVICE) as PowerManager

            val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                powerManager.currentThermalStatus
            } else {
                -1
            }

            val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    powerManager.getThermalHeadroom(10)
                } catch (_: Exception) {
                    Float.NaN
                }
            } else {
                Float.NaN
            }

            ThermalSnapshot(
                status = status,
                statusName = thermalStatusName(status),
                headroom = headroom
            )
        } catch (e: Exception) {
            Log.w(TAG, "thermalSnapshot failed", e)
            ThermalSnapshot(-1, "UNAVAILABLE", Float.NaN)
        }

        synchronized(cacheLock) {
            cachedThermal = snapshot
            thermalCachedAtElapsedMs = now
        }

        return snapshot
    }

    private fun powerSnapshot(context: Context): PowerSnapshot {
        val sampledAtElapsedMs =
            SystemClock.elapsedRealtime()
        return try {
            val powerManager =
                context.getSystemService(Context.POWER_SERVICE) as PowerManager

            val idle = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    powerManager.isDeviceIdleMode

            PowerSnapshot(
                interactive = powerManager.isInteractive,
                deviceIdle = idle,
                valid = true,
                sampledAtElapsedMs = sampledAtElapsedMs
            )
        } catch (e: Exception) {
            Log.w(TAG, "powerSnapshot failed", e)
            PowerSnapshot(
                interactive = false,
                deviceIdle = false,
                valid = false,
                sampledAtElapsedMs = sampledAtElapsedMs
            )
        }
    }

    private fun batteryTrendJson(
        sampleCount: Int,
        trend: BatteryTrendObservation
    ): JSONObject {
        return JSONObject()
            .put("state", trend.state.name)
            .put("sampleCount", sampleCount)
            .put(
                "sampleCapacity",
                batterySampleHistory.capacity
            )
            .put(
                "oldestSampleAtElapsedMs",
                trend.oldestSampleAtElapsedMs
            )
            .put(
                "newestSampleAtElapsedMs",
                trend.newestSampleAtElapsedMs
            )
            .put("durationMs", trend.durationMs)
            .put("levelChange", trend.levelChange)
            .put(
                "levelChangePerHour",
                trend.levelChangePerHour
                    ?: JSONObject.NULL
            )
            .put(
                "estimatedTimeToBoundaryMs",
                trend.estimatedTimeToBoundaryMs
                    ?: JSONObject.NULL
            )
    }

    private fun sampleAgeMs(
        nowElapsedMs: Long,
        sampledAtElapsedMs: Long
    ): Long {
        if (sampledAtElapsedMs < 0L) {
            return -1L
        }
        return (
            nowElapsedMs -
                sampledAtElapsedMs
        ).coerceAtLeast(0L)
    }

    private fun thermalStatusName(status: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return "UNAVAILABLE"
        }

        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
    }

    private fun logStatusSample(
        deviceName: String,
        capture: CaptureStateStore.Snapshot,
        thermal: ThermalSnapshot,
        temperatureC: Double
    ) {
        val now = SystemClock.elapsedRealtime()

        synchronized(cacheLock) {
            if (now - lastStatusLogAtElapsedMs < STATUS_LOG_INTERVAL_MS) {
                return
            }
            lastStatusLogAtElapsedMs = now
        }

        Log.i(
            TAG,
            "name=$deviceName state=${capture.state} " +
                    "frames=${capture.encodedFrameCount} frameAgeMs=${capture.frameAgeMs} " +
                    "clients=${capture.rtspClientCount} thermal=${thermal.statusName} " +
                    "headroom=${thermal.headroom} batteryTempC=$temperatureC"
        )
    }

    @SuppressLint("HardwareIds", "MissingPermission")
    fun getSerial(): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val serial = Build.getSerial()
                if (serial == Build.UNKNOWN) "UNKNOWN" else serial
            } else {
                @Suppress("DEPRECATION")
                val serial = Build.SERIAL
                if (serial == Build.UNKNOWN) "UNKNOWN" else serial
            }
        } catch (_: Exception) {
            "UNKNOWN"
        }
    }
}

internal object AgentRtspEndpointPolicy {
    fun currentUrl(
        ipv4: String,
        rtspPort: Int,
        streamGeneration: Int
    ): String {
        if (
            ipv4.isBlank() ||
            ipv4 == "0.0.0.0"
        ) {
            return ""
        }
        return "rtsp://$ipv4:$rtspPort/live/" +
            streamGeneration
    }
}