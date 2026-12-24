package tdg.oculuswirelessadb.agent

internal enum class AppUpdateReadiness {
    UNKNOWN,
    UP_TO_DATE,
    AVAILABLE,
    DEFERRED,
    CONSENT_REQUIRED,
    READY,
    FAILED
}

internal data class AppUpdateReadinessEvidence(
    val versionStatusKnown: Boolean,
    val updateAvailable: Boolean,
    val lessonActive: Boolean,
    val contentActive: Boolean,
    val captureOrRecoveryActive: Boolean,
    val commandInProgress: Boolean,
    val deviceStateKnown: Boolean,
    val online: Boolean?,
    val powerConditionsMet: Boolean?,
    val consentRequired: Boolean,
    val consentGranted: Boolean,
    val downloadReady: Boolean,
    val previousOperationFailed: Boolean = false
)

internal object AppUpdateReadinessPolicy {
    fun evaluate(
        evidence: AppUpdateReadinessEvidence
    ): AppUpdateReadiness {
        if (
            !evidence.versionStatusKnown ||
            !evidence.deviceStateKnown ||
            evidence.online == null ||
            evidence.powerConditionsMet == null
        ) {
            return AppUpdateReadiness.UNKNOWN
        }

        if (evidence.previousOperationFailed) {
            return AppUpdateReadiness.FAILED
        }

        if (!evidence.updateAvailable) {
            return AppUpdateReadiness.UP_TO_DATE
        }

        if (
            evidence.lessonActive ||
            evidence.contentActive ||
            evidence.captureOrRecoveryActive ||
            evidence.commandInProgress ||
            !evidence.online ||
            !evidence.powerConditionsMet
        ) {
            return AppUpdateReadiness.DEFERRED
        }

        if (
            evidence.consentRequired &&
            !evidence.consentGranted
        ) {
            return AppUpdateReadiness.CONSENT_REQUIRED
        }

        return if (evidence.downloadReady) {
            AppUpdateReadiness.READY
        } else {
            AppUpdateReadiness.AVAILABLE
        }
    }
}
