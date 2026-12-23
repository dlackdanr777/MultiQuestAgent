package tdg.oculuswirelessadb.agent

internal enum class CaptureRequestOrigin(
    val wireValue: String
) {
    LOCAL_UI("LOCAL_UI"),
    MANAGER_COMMAND("MANAGER_COMMAND"),
    AUTOMATIC("AUTOMATIC"),
    UNKNOWN("UNKNOWN");

    companion object {
        fun decode(value: String?): CaptureRequestOrigin {
            return values().firstOrNull {
                it.wireValue.equals(
                    value?.trim(),
                    ignoreCase = true
                )
            } ?: UNKNOWN
        }
    }
}

internal data class CaptureRequestPauseSnapshot(
    val pauseGeneration: Long,
    val captureIntentSessionId: String,
    val explicitlyStopped: Boolean
)

internal object CaptureRequestSourcePolicy {
    fun canExplicitlyResume(origin: CaptureRequestOrigin): Boolean {
        return origin == CaptureRequestOrigin.LOCAL_UI ||
                origin == CaptureRequestOrigin.MANAGER_COMMAND
    }

    fun canProcessServiceRequest(
        origin: CaptureRequestOrigin,
        operationPending: Boolean,
        expectedPauseGeneration: Long,
        currentPauseGeneration: Long
    ): Boolean {
        return canExplicitlyResume(origin) &&
                operationPending &&
                expectedPauseGeneration == currentPauseGeneration
    }

    fun canLaunchPermissionActivity(
        origin: CaptureRequestOrigin,
        retryTicketCurrent: Boolean,
        operationPending: Boolean,
        recoveryCurrent: Boolean,
        explicitlyStopped: Boolean,
        expectedPauseGeneration: Long,
        currentPauseGeneration: Long
    ): Boolean {
        return origin != CaptureRequestOrigin.UNKNOWN &&
                retryTicketCurrent &&
                operationPending &&
                recoveryCurrent &&
                !explicitlyStopped &&
                expectedPauseGeneration == currentPauseGeneration
    }

    fun shouldShowAgentUi(
        origin: CaptureRequestOrigin,
        explicitlyStopped: Boolean,
        expectedPauseGeneration: Long,
        currentPauseGeneration: Long
    ): Boolean {
        return origin == CaptureRequestOrigin.LOCAL_UI &&
                !explicitlyStopped &&
                expectedPauseGeneration == currentPauseGeneration
    }

    fun shouldKeepPendingRecovery(
        pendingPriority: Int,
        incomingPriority: Int,
        pendingDueAtElapsedMs: Long,
        incomingDueAtElapsedMs: Long,
        pendingOperationId: String,
        incomingOperationId: String,
        incomingExplicit: Boolean
    ): Boolean {
        if (pendingPriority > incomingPriority) {
            return true
        }
        if (pendingPriority < incomingPriority) {
            return false
        }
        if (pendingDueAtElapsedMs > incomingDueAtElapsedMs) {
            return false
        }

        if (incomingExplicit) {
            return incomingOperationId.isNotBlank() &&
                    incomingOperationId ==
                    pendingOperationId
        }
        return true
    }

    fun isStopCancellationCurrent(
        expectedStopGeneration: Long,
        currentPauseGeneration: Long
    ): Boolean {
        return expectedStopGeneration ==
                currentPauseGeneration
    }

    fun canProcessManagerCaptureCommand(
        manuallyStopped: Boolean,
        explicitlyAllowedByManager: Boolean
    ): Boolean {
        return !manuallyStopped ||
                explicitlyAllowedByManager
    }

    fun acceptedManagerRequestGeneration(
        snapshot: CaptureRequestPauseSnapshot,
        explicitlyAllowedByManager: Boolean,
        expectedCaptureIntentSessionId: String? = null,
        expectedCaptureIntentRevision: Long? = null
    ): Long? {
        return if (
            canProcessManagerCaptureCommand(
                manuallyStopped =
                    snapshot.explicitlyStopped,
                explicitlyAllowedByManager =
                    explicitlyAllowedByManager
            ) &&
            isExpectedCaptureIntentCurrent(
                snapshot = snapshot,
                expectedCaptureIntentSessionId =
                    expectedCaptureIntentSessionId,
                expectedCaptureIntentRevision =
                    expectedCaptureIntentRevision
            )
        ) {
            snapshot.pauseGeneration
        } else {
            null
        }
    }

    private fun isExpectedCaptureIntentCurrent(
        snapshot: CaptureRequestPauseSnapshot,
        expectedCaptureIntentSessionId: String?,
        expectedCaptureIntentRevision: Long?
    ): Boolean {
        val hasExpectedSession =
            !expectedCaptureIntentSessionId.isNullOrBlank()
        val hasExpectedRevision =
            expectedCaptureIntentRevision != null

        if (
            !hasExpectedSession &&
            !hasExpectedRevision
        ) {
            return !snapshot.explicitlyStopped
        }
        if (
            !hasExpectedSession ||
            !hasExpectedRevision
        ) {
            return false
        }

        return snapshot.captureIntentSessionId ==
                expectedCaptureIntentSessionId &&
                snapshot.pauseGeneration ==
                expectedCaptureIntentRevision
    }

    fun pauseGenerationForDispatch(
        acceptedPauseGeneration: Long?,
        currentPauseGeneration: Long
    ): Long {
        return acceptedPauseGeneration
            ?: currentPauseGeneration
    }
}
