package tdg.oculuswirelessadb.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log

/** Query codec metadata once at setup. Never change a running stream. */
internal object EncoderPreference {
    private const val TAG = "MQ-Encoder"

    fun kind(codec: MediaCodec): String = try {
        val info = codec.codecInfo
        when {
            info.isHardwareAccelerated && !info.isSoftwareOnly -> "hardware"
            info.isSoftwareOnly && !info.isHardwareAccelerated -> "software"
            else -> "unknown"
        }
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Codec classification unavailable", failure)
        "unknown"
    }

    fun candidate(current: MediaCodec, format: MediaFormat): String? {
        if (kind(current) != "software") return null
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                try {
                    if (!info.isEncoder || info.isAlias || !info.isHardwareAccelerated ||
                        info.isSoftwareOnly || info.name == current.name ||
                        info.supportedTypes.none { it.equals(mime, ignoreCase = true) }
                    ) return@firstOrNull false
                    val caps = info.getCapabilitiesForType(mime)
                    caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                        caps.encoderCapabilities.isBitrateModeSupported(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        ) && caps.isFormatSupported(format)
                } catch (failure: RuntimeException) {
                    Log.w(TAG, "Ignoring incomplete AVC capability metadata", failure)
                    false
                }
            }?.name
        } catch (failure: RuntimeException) {
            Log.w(TAG, "AVC list unavailable, retaining platform default", failure)
            null
        }
    }
}
