package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdateReadinessPolicyTest {
    @Test
    fun `all required evidence must be known`() {
        assertEquals(
            AppUpdateReadiness.UNKNOWN,
            evaluate(versionStatusKnown = false)
        )
        assertEquals(
            AppUpdateReadiness.UNKNOWN,
            evaluate(deviceStateKnown = false)
        )
        assertEquals(
            AppUpdateReadiness.UNKNOWN,
            evaluate(online = null)
        )
        assertEquals(
            AppUpdateReadiness.UNKNOWN,
            evaluate(powerConditionsMet = null)
        )
    }

    @Test
    fun `failed operation and no update are distinct terminal states`() {
        assertEquals(
            AppUpdateReadiness.FAILED,
            evaluate(previousOperationFailed = true)
        )
        assertEquals(
            AppUpdateReadiness.UP_TO_DATE,
            evaluate(updateAvailable = false)
        )
    }

    @Test
    fun `active classroom content capture recovery or command defers`() {
        listOf(
            evaluate(lessonActive = true),
            evaluate(contentActive = true),
            evaluate(captureOrRecoveryActive = true),
            evaluate(commandInProgress = true),
            evaluate(online = false),
            evaluate(powerConditionsMet = false)
        ).forEach {
            assertEquals(AppUpdateReadiness.DEFERRED, it)
        }
    }

    @Test
    fun `consent precedes availability and download readiness`() {
        assertEquals(
            AppUpdateReadiness.CONSENT_REQUIRED,
            evaluate(
                consentRequired = true,
                consentGranted = false,
                downloadReady = true
            )
        )
        assertEquals(
            AppUpdateReadiness.READY,
            evaluate(
                consentRequired = true,
                consentGranted = true,
                downloadReady = true
            )
        )
        assertEquals(
            AppUpdateReadiness.AVAILABLE,
            evaluate(downloadReady = false)
        )
    }

    private fun evaluate(
        versionStatusKnown: Boolean = true,
        updateAvailable: Boolean = true,
        lessonActive: Boolean = false,
        contentActive: Boolean = false,
        captureOrRecoveryActive: Boolean = false,
        commandInProgress: Boolean = false,
        deviceStateKnown: Boolean = true,
        online: Boolean? = true,
        powerConditionsMet: Boolean? = true,
        consentRequired: Boolean = false,
        consentGranted: Boolean = false,
        downloadReady: Boolean = false,
        previousOperationFailed: Boolean = false
    ): AppUpdateReadiness {
        return AppUpdateReadinessPolicy.evaluate(
            AppUpdateReadinessEvidence(
                versionStatusKnown = versionStatusKnown,
                updateAvailable = updateAvailable,
                lessonActive = lessonActive,
                contentActive = contentActive,
                captureOrRecoveryActive =
                    captureOrRecoveryActive,
                commandInProgress = commandInProgress,
                deviceStateKnown = deviceStateKnown,
                online = online,
                powerConditionsMet = powerConditionsMet,
                consentRequired = consentRequired,
                consentGranted = consentGranted,
                downloadReady = downloadReady,
                previousOperationFailed =
                    previousOperationFailed
            )
        )
    }
}
