package tdg.oculuswirelessadb.agent

import org.json.JSONObject

object AgentHttpContract {
    const val API_VERSION = 7

    enum class ValueType {
        STRING,
        NUMBER,
        BOOLEAN
    }

    internal val requiredStatusTypes = mapOf(
        "ok" to ValueType.BOOLEAN,
        "apiVersion" to ValueType.NUMBER,
        "deviceName" to ValueType.STRING,
        "deviceNameSource" to ValueType.STRING,
        "deviceId" to ValueType.STRING,
        "deviceIdAvailable" to ValueType.BOOLEAN,
        "deviceIdState" to ValueType.STRING,
        "model" to ValueType.STRING,
        "serial" to ValueType.STRING,
        "ip" to ValueType.STRING,
        "statusPort" to ValueType.NUMBER,
        "rtspPort" to ValueType.NUMBER,
        "rtspUrl" to ValueType.STRING,
        "battery" to ValueType.NUMBER,
        "isCharging" to ValueType.BOOLEAN,
        "chargingStatus" to ValueType.STRING,
        "interactive" to ValueType.BOOLEAN,
        "deviceIdle" to ValueType.BOOLEAN,
        "agentVersion" to ValueType.STRING,
        "streamState" to ValueType.STRING,
        "streamGeneration" to ValueType.NUMBER,
        "encodedFrameCount" to ValueType.NUMBER,
        "lastFrameAtMs" to ValueType.NUMBER,
        "frameAgeMs" to ValueType.NUMBER,
        "rtspClientCount" to ValueType.NUMBER,
        "streamWidth" to ValueType.NUMBER,
        "streamHeight" to ValueType.NUMBER,
        "streamFps" to ValueType.NUMBER,
        "streamBitrate" to ValueType.NUMBER,
        "captureServiceAlive" to ValueType.BOOLEAN,
        "captureCleanupInProgress" to ValueType.BOOLEAN,
        "activeCaptureOperationId" to ValueType.STRING,
        "lastCaptureError" to ValueType.STRING,
        "timestamp" to ValueType.NUMBER
    )

    val requiredStatusFields = requiredStatusTypes.keys

    fun hasExpectedType(value: Any?, type: ValueType): Boolean {
        if (value == null || value == JSONObject.NULL) {
            return false
        }
        return when (type) {
            ValueType.STRING -> value is String
            ValueType.NUMBER -> value is Number
            ValueType.BOOLEAN -> value is Boolean
        }
    }

    fun verifyStatus(json: JSONObject): JSONObject {
        val missing = requiredStatusTypes.keys.filterNot(json::has)
        check(missing.isEmpty()) {
            "Agent status contract missing fields: ${missing.joinToString()}"
        }

        val invalidTypes = requiredStatusTypes
            .filter { (field, type) ->
                !hasExpectedType(json.opt(field), type)
            }
            .keys
        check(invalidTypes.isEmpty()) {
            "Agent status contract invalid field types: ${invalidTypes.joinToString()}"
        }
        check(json.optInt("apiVersion") == API_VERSION) {
            "Agent status API version mismatch"
        }
        return json
    }
}
