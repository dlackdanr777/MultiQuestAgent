package tdg.oculuswirelessadb.agent

import org.json.JSONObject
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * HTTP 명령의 "요청 접수"와 "실제 완료"를 구분하기 위한 메모리 작업 저장소입니다.
 *
 * 앱 실행은 StoryWing APP_STATE 방송으로, 캡처 시작은 첫 인코딩 프레임으로 완료됩니다.
 * 프로세스가 재시작되면 작업 이력은 초기화되며, WPF는 해당 경우 /status로 실제 상태를 재판정합니다.
 */
object AgentOperationStore {

    const val TYPE_LAUNCH = "launch"
    const val TYPE_APP_COMMAND = "appCommand"
    const val TYPE_STOP = "stop"
    const val TYPE_STOP_ALL = "stopAllStoryWing"
    const val TYPE_CAPTURE_START = "captureStart"
    const val TYPE_CAPTURE_RESTART = "captureRestart"
    const val TYPE_WAKE = "wake"

    const val STATE_ACCEPTED = "ACCEPTED"
    const val STATE_DISPATCHED = "DISPATCHED"
    const val STATE_WAITING_PERMISSION = "WAITING_PERMISSION"
    const val STATE_STARTING = "STARTING"
    const val STATE_COMPLETED = "COMPLETED"
    const val STATE_FAILED = "FAILED"
    const val STATE_CANCELLED = "CANCELLED"

    private const val MAX_OPERATIONS = 100
    private const val CONTENT_REQUEST_TTL_MS = 60_000L
    private const val MAX_CONTENT_REQUESTS = 100
    private const val DISPATCH_PENDING = 0
    private const val DISPATCH_RESERVED = 1
    private const val DISPATCH_CONFIRMED = 2
    private const val DISPATCH_CANCELLED = 3
    private val RECEIPT_ACK_STATUSES =
        setOf(
            "received",
            "stored",
            "ok"
        )
    private val APPLIED_ACK_STATUSES =
        setOf(
            "applied",
            "completed"
        )
    private val FAILED_ACK_STATUSES =
        setOf(
            "failed",
            "error"
        )

    enum class ContentAdmissionState {
        NEW,
        DUPLICATE,
        STALE,
        CONFLICT
    }

    data class ContentAdmission(
        val state: ContentAdmissionState,
        val operationId: String = ""
    )

    private data class MutableOperation(
        val id: String,
        val type: String,
        val target: String,
        val reason: String,
        val acceptedAtMs: Long,
        var state: String,
        var updatedAtMs: Long,
        var completedAtMs: Long,
        var retryable: Boolean,
        var message: String,
        var detailsJson: String
    )

    private val lock = Any()
    private val operations = LinkedHashMap<String, MutableOperation>()
    private val appCommandReceipts =
        LinkedHashMap<String, ContentRequestReceipt>()
    private val launchReceipts =
        LinkedHashMap<String, ContentRequestReceipt>()
    private val appCommandDispatchGates =
        LinkedHashMap<String, AtomicInteger>()
    private val appCommandDispatchCompletions =
        LinkedHashMap<String, CountDownLatch>()
    private var latestOperationId: String = ""
    private var activeObservedFor: String = ""
    private var latestAppCommandRequestId: String = ""

    private data class ContentRequestReceipt(
        var operationId: String,
        val target: String,
        val command: String,
        val payloadFingerprint: String,
        val expiresAtElapsedMs: Long,
        val payload: String,
        var ackStatus: String = "",
        var rejectedAtElapsedMs: Long? = null,
        var manualRetryUsed: Boolean = false,
        var revoked: Boolean = false
    )

    data class LessonReplay(
        val operationId: String,
        val payload: String
    )

    fun begin(
        type: String,
        target: String = "",
        reason: String = ""
    ): String = synchronized(lock) {
        beginLocked(type, target, reason)
    }

    private fun beginLocked(
        type: String,
        target: String,
        reason: String
    ): String {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()

        operations[id] = MutableOperation(
            id = id,
            type = type.trim(),
            target = target.trim(),
            reason = reason.trim(),
            acceptedAtMs = now,
            state = STATE_ACCEPTED,
            updatedAtMs = now,
            completedAtMs = 0L,
            retryable = false,
            message = "",
            detailsJson = ""
        )

        latestOperationId = id
        if (type == TYPE_APP_COMMAND) {
            appCommandDispatchGates[id] =
                AtomicInteger(
                    DISPATCH_PENDING
                )
        }
        pruneLocked()
        return id
    }

    fun admitAppCommand(
        requestId: String,
        target: String,
        command: String,
        payloadFingerprint: String,
        nowElapsedMs: Long
    ): ContentAdmission {
        var completions =
            emptyList<CountDownLatch>()
        val admission =
            synchronized(lock) {
                pruneContentRequestsLocked(nowElapsedMs)

                appCommandReceipts[requestId]?.let { receipt ->
                    if (receipt.revoked) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.STALE,
                            receipt.operationId
                        )
                    }
                    return@synchronized if (
                        receipt.target == target &&
                        receipt.command == command &&
                        receipt.payloadFingerprint ==
                            payloadFingerprint
                    ) {
                        ContentAdmission(
                            ContentAdmissionState.DUPLICATE,
                            receipt.operationId
                        )
                    } else {
                        ContentAdmission(
                            ContentAdmissionState.CONFLICT,
                            receipt.operationId
                        )
                    }
                }

                launchReceipts[requestId]?.let { receipt ->
                    if (receipt.revoked) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.STALE,
                            receipt.operationId
                        )
                    }
                    if (receipt.target != target) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.CONFLICT,
                            receipt.operationId
                        )
                    }
                }

                cancelPendingAppCommandsExceptLocked(
                    "",
                    keepRequestId = requestId
                )
                completions =
                    allDispatchCompletionsLocked()
                val operationId =
                    beginLocked(
                        TYPE_APP_COMMAND,
                        target,
                        command
                    )
                appCommandReceipts[requestId] =
                    ContentRequestReceipt(
                        operationId = operationId,
                        target = target,
                        command = command,
                        payloadFingerprint =
                            payloadFingerprint,
                        expiresAtElapsedMs =
                            nowElapsedMs +
                                CONTENT_REQUEST_TTL_MS,
                        payload = payloadFingerprint
                    )
                trimContentReceiptsLocked()
                latestAppCommandRequestId =
                    requestId

                ContentAdmission(
                    ContentAdmissionState.NEW,
                    operationId
                )
            }
        awaitDispatchCompletions(
            completions
        )
        return admission
    }

    fun admitContentLaunch(
        requestId: String,
        target: String,
        payloadFingerprint: String,
        reason: String,
        nowElapsedMs: Long
    ): ContentAdmission {
        val admission =
            synchronized(lock) {
                pruneContentRequestsLocked(
                    nowElapsedMs
                )

                launchReceipts[requestId]
                    ?.let { receipt ->
                    if (receipt.revoked) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.STALE,
                            receipt.operationId
                        )
                    }
                    return@synchronized ContentAdmission(
                        if (
                            receipt.target == target &&
                            receipt.payloadFingerprint ==
                                payloadFingerprint
                        ) {
                            ContentAdmissionState.DUPLICATE
                        } else {
                            ContentAdmissionState.CONFLICT
                        },
                        receipt.operationId
                    )
                }

                val appReceipt =
                    appCommandReceipts[requestId]
                if (appReceipt != null) {
                    if (appReceipt.revoked) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.STALE,
                            appReceipt.operationId
                        )
                    }
                    if (appReceipt.target != target) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.CONFLICT,
                            appReceipt.operationId
                        )
                    }

                    val appState =
                        operations[
                            appReceipt.operationId
                        ]?.state.orEmpty()
                    if (
                        appState.isBlank() ||
                        appState == STATE_CANCELLED ||
                        latestAppCommandRequestId !=
                            requestId
                    ) {
                        return@synchronized ContentAdmission(
                            ContentAdmissionState.STALE,
                            appReceipt.operationId
                        )
                    }
                }

                val operationId =
                    beginLocked(
                        TYPE_LAUNCH,
                        target,
                        reason
                    )
                launchReceipts[requestId] =
                    ContentRequestReceipt(
                        operationId = operationId,
                        target = target,
                        command = "",
                        payloadFingerprint =
                            payloadFingerprint,
                        expiresAtElapsedMs =
                            nowElapsedMs +
                                CONTENT_REQUEST_TTL_MS,
                        payload = ""
                    )
                trimContentReceiptsLocked()

                ContentAdmission(
                    ContentAdmissionState.NEW,
                    operationId
                )
            }
        return admission
    }

    fun markDispatched(
        operationId: String,
        message: String = "",
        details: JSONObject? = null
    ) {
        update(
            operationId = operationId,
            state = STATE_DISPATCHED,
            message = message,
            retryable = false,
            details = details
        )
    }

    fun markWaitingPermission(
        operationId: String,
        message: String = ""
    ) {
        update(
            operationId = operationId,
            state = STATE_WAITING_PERMISSION,
            message = message,
            retryable = true
        )
    }

    fun markStarting(
        operationId: String,
        message: String = ""
    ) {
        update(
            operationId = operationId,
            state = STATE_STARTING,
            message = message,
            retryable = true
        )
    }

    fun complete(
        operationId: String,
        message: String = "",
        details: JSONObject? = null
    ) {
        update(
            operationId = operationId,
            state = STATE_COMPLETED,
            message = message,
            retryable = false,
            details = details
        )
    }

    fun fail(
        operationId: String,
        message: String,
        retryable: Boolean,
        details: JSONObject? = null
    ) {
        update(
            operationId = operationId,
            state = STATE_FAILED,
            message = message,
            retryable = retryable,
            details = details
        )
    }

    fun recordLessonAck(
        operationId: String,
        target: String,
        command: String,
        requestId: String,
        status: String,
        message: String,
        nowElapsedMs: Long
    ): Boolean = synchronized(lock) {
        pruneContentRequestsLocked(
            nowElapsedMs
        )
        val receipt =
            appCommandReceipts[requestId]
                ?: return@synchronized false
        val operation =
            operations[operationId]
                ?: return@synchronized false
        if (
            receipt.revoked ||
            receipt.operationId != operationId ||
            receipt.target != target ||
            receipt.command != command ||
            operation.type != TYPE_APP_COMMAND ||
            operation.target != target ||
            operation.reason != command ||
            operation.state == STATE_CANCELLED
        ) {
            return@synchronized false
        }

        val normalized =
            status.trim().lowercase()
        val received =
            normalized in RECEIPT_ACK_STATUSES
        val applied =
            normalized in APPLIED_ACK_STATUSES
        val rejected =
            normalized == "rejected"
        val failed =
            normalized in FAILED_ACK_STATUSES
        val timedOut =
            operation.state == STATE_FAILED &&
                operation.message ==
                    "app_command_ack_timeout"

        when {
            applied -> {
                if (
                    operation.state ==
                        STATE_CANCELLED ||
                    (
                        operation.state ==
                            STATE_FAILED &&
                        !timedOut
                    ) ||
                    (
                        operation.state ==
                            STATE_COMPLETED &&
                        receipt.ackStatus !in
                            RECEIPT_ACK_STATUSES
                        )
                ) {
                    return@synchronized false
                }
                setOperationStateLocked(
                    operation,
                    STATE_COMPLETED,
                    "COMMAND_ACK_$normalized",
                    false,
                    lessonAckDetailsJson(
                        target,
                        command,
                        requestId,
                        normalized,
                        message,
                        receipt.manualRetryUsed
                    )
                )
                receipt.ackStatus =
                    normalized
            }
            received -> {
                if (
                    operation.state ==
                        STATE_COMPLETED &&
                    receipt.ackStatus in
                        APPLIED_ACK_STATUSES
                ) {
                    return@synchronized true
                }
                if (
                    isTerminalState(
                        operation.state
                    ) &&
                    !timedOut
                ) {
                    return@synchronized false
                }
                if (
                    operation.state ==
                        STATE_FAILED &&
                    operation.message !=
                        "app_command_ack_timeout"
                ) {
                    return@synchronized false
                }
                setOperationStateLocked(
                    operation,
                    STATE_COMPLETED,
                    "COMMAND_ACK_$normalized",
                    false,
                    lessonAckDetailsJson(
                        target,
                        command,
                        requestId,
                        normalized,
                        message,
                        receipt.manualRetryUsed
                    )
                )
                receipt.ackStatus =
                    normalized
            }
            rejected -> {
                if (
                    isTerminalState(
                        operation.state
                    ) &&
                    !timedOut
                ) {
                    if (
                        operation.state ==
                            STATE_COMPLETED &&
                        receipt.ackStatus in
                            RECEIPT_ACK_STATUSES
                    ) {
                        setOperationStateLocked(
                            operation,
                            STATE_FAILED,
                            "COMMAND_ACK_rejected",
                            false,
                            lessonAckDetailsJson(
                                target,
                                command,
                                requestId,
                                normalized,
                                message,
                                false
                            )
                        )
                        receipt.ackStatus =
                            normalized
                        return@synchronized true
                    }
                    return@synchronized false
                }
                receipt.ackStatus =
                    normalized
                receipt.rejectedAtElapsedMs =
                    nowElapsedMs
                setOperationStateLocked(
                    operation,
                    STATE_FAILED,
                    "COMMAND_ACK_rejected",
                    !receipt.manualRetryUsed,
                    lessonAckDetailsJson(
                        target,
                        command,
                        requestId,
                        normalized,
                        message,
                        !receipt.manualRetryUsed
                    )
                )
            }
            failed -> {
                if (
                    isTerminalState(
                        operation.state
                    ) &&
                    !timedOut
                ) {
                    return@synchronized false
                }
                receipt.ackStatus =
                    normalized
                setOperationStateLocked(
                    operation,
                    STATE_FAILED,
                    "COMMAND_ACK_$normalized",
                    false,
                    lessonAckDetailsJson(
                        target,
                        command,
                        requestId,
                        normalized,
                        message,
                        false
                    )
                )
            }
            else -> {
                if (
                    isTerminalState(
                        operation.state
                    ) &&
                    !timedOut
                ) {
                    return@synchronized false
                }
                receipt.ackStatus =
                    normalized
                setOperationStateLocked(
                    operation,
                    STATE_FAILED,
                    "unknown_command_ack",
                    false,
                    lessonAckDetailsJson(
                        target,
                        command,
                        requestId,
                        normalized,
                        message,
                        false
                    )
                )
            }
        }
        true
    }

    fun claimRejectedLesson(
        operationId: String,
        target: String,
        command: String,
        requestId: String,
        nowElapsedMs: Long
    ): LessonReplay? =
        synchronized(lock) {
            pruneContentRequestsLocked(
                nowElapsedMs
            )
            val receipt =
                appCommandReceipts[requestId]
                    ?: return@synchronized null
            val operation =
                operations[operationId]
                    ?: return@synchronized null
            val rejectedAt =
                receipt.rejectedAtElapsedMs
                    ?: return@synchronized null
            if (
                receipt.revoked ||
                receipt.manualRetryUsed ||
                receipt.operationId !=
                    operationId ||
                receipt.target != target ||
                receipt.command != command ||
                receipt.ackStatus !=
                    "rejected" ||
                operation.type !=
                    TYPE_APP_COMMAND ||
                operation.target != target ||
                operation.reason != command ||
                operation.state !=
                    STATE_FAILED ||
                !operation.retryable ||
                operation.message !=
                    "COMMAND_ACK_rejected" ||
                nowElapsedMs < rejectedAt ||
                nowElapsedMs -
                    rejectedAt >=
                    CONTENT_REQUEST_TTL_MS
            ) {
                return@synchronized null
            }

            operation.retryable = false
            receipt.manualRetryUsed = true
            val nextOperationId =
                beginLocked(
                    TYPE_APP_COMMAND,
                    target,
                    command
                )
            val next =
                operations[nextOperationId]
                    ?: return@synchronized null
            val now =
                System.currentTimeMillis()
            next.state =
                STATE_DISPATCHED
            next.updatedAtMs =
                now
            next.message =
                "lesson_replay"
            next.detailsJson =
                lessonReplayDetailsJson(
                    target,
                    command,
                    requestId,
                    operationId
                )
            receipt.operationId =
                nextOperationId
            receipt.ackStatus = ""
            receipt.rejectedAtElapsedMs =
                null
            latestAppCommandRequestId =
                requestId
            LessonReplay(
                nextOperationId,
                receipt.payload
            )
        }

    fun cancel(
        operationId: String,
        message: String = "cancelled"
    ) {
        var completions =
            emptyList<CountDownLatch>()
        synchronized(lock) {
            val operation =
                operations[operationId]
                    ?: return
            if (
                isTerminalState(
                    operation.state
                )
            ) {
                return
            }
            cancelOperationStateOnlyLocked(
                operation,
                message
            )
            revokeReceiptsForOperationLocked(
                operationId,
                message
            )
            if (
                operation.type ==
                    TYPE_LAUNCH
            ) {
                completions =
                    allDispatchCompletionsLocked()
            }
        }
        awaitDispatchCompletions(
            completions
        )
    }

    private fun allDispatchCompletionsLocked(
        keepOperationId: String = ""
    ): List<CountDownLatch> {
        return appCommandDispatchCompletions
            .asSequence()
            .filter {
                it.key != keepOperationId
            }
            .map {
                it.value
            }
            .distinct()
            .toList()
    }

    private fun targetDispatchCompletionsLocked(
        target: String
    ): List<CountDownLatch> {
        return appCommandDispatchCompletions
            .asSequence()
            .filter {
                operations[it.key]
                    ?.target
                    ?.equals(
                        target,
                        ignoreCase = true
                    ) == true
            }
            .map {
                it.value
            }
            .distinct()
            .toList()
    }

    private fun awaitDispatchCompletions(
        completions: List<CountDownLatch>
    ) {
        completions.forEach {
            it.await()
        }
    }

    fun stateOf(operationId: String): String? = synchronized(lock) {
        operations[operationId]?.state
    }

    fun messageOf(
        operationId: String
    ): String? = synchronized(lock) {
        operations[operationId]
            ?.message
    }

    // Only successful or still-live launches are eligible within the existing time window.
    fun canMergeLaunch(operationId: String): Boolean = synchronized(lock) {
        val op = operations[operationId] ?: return@synchronized false
        op.type == TYPE_LAUNCH && when (op.state) {
            STATE_ACCEPTED, STATE_DISPATCHED, STATE_STARTING, STATE_COMPLETED -> true
            else -> false
        }
    }

    fun claimLatestUnsentLaunch(
        id: String,
        target: String,
        claimGeneration: () -> Boolean
    ): Boolean = synchronized(lock) {
        val operation =
            operations[id]
                ?: return@synchronized false
        if (
            latestOperationId != id ||
            activeObservedFor == id ||
            operation.type != TYPE_LAUNCH ||
            operation.target != target ||
            operation.state != STATE_FAILED ||
            !operation.retryable ||
            operation.message !=
                "launch_not_sent" ||
            !claimGeneration()
        ) {
            return@synchronized false
        }
        operation.retryable = false
        true
    }

    fun isPending(operationId: String): Boolean = synchronized(lock) {
        val state = operations[operationId]?.state ?: return@synchronized false
        !isTerminalState(state)
    }

    fun tryBeginAppCommandDispatch(
        operationId: String
    ): Boolean = synchronized(lock) {
        val operation =
            operations[operationId]
                ?: return@synchronized false
        if (
            operation.type !=
                TYPE_APP_COMMAND ||
            isTerminalState(
                operation.state
            )
        ) {
            return@synchronized false
        }

        val gate =
            appCommandDispatchGates
                .getOrPut(operationId) {
                    AtomicInteger(
                        DISPATCH_PENDING
                    )
                }
        if (
            !gate.compareAndSet(
                DISPATCH_PENDING,
                DISPATCH_RESERVED
            )
        ) {
            return@synchronized false
        }
        appCommandDispatchCompletions[operationId] =
            CountDownLatch(1)
        true
    }

    fun confirmAppCommandDispatch(
        operationId: String
    ): Boolean {
        val gate =
            synchronized(lock) {
                appCommandDispatchGates[
                    operationId
                ]
                    ?: return false
            }
        return gate.compareAndSet(
            DISPATCH_RESERVED,
            DISPATCH_CONFIRMED
        )
    }

    fun finishAppCommandDispatch(
        operationId: String
    ) {
        val completion =
            synchronized(lock) {
                val operation =
                    operations[operationId]
                val gate =
                    appCommandDispatchGates[
                        operationId
                    ]
                if (
                    operation == null ||
                    isTerminalState(
                        operation.state
                    )
                ) {
                    gate?.set(
                        DISPATCH_CANCELLED
                    )
                } else {
                    gate?.compareAndSet(
                        DISPATCH_CONFIRMED,
                        DISPATCH_PENDING
                    )
                }
                appCommandDispatchCompletions
                    .remove(operationId)
            }
        completion?.countDown()
    }

    fun getJson(operationId: String): JSONObject? = synchronized(lock) {
        operations[operationId]?.let(::toJsonLocked)
    }

    fun latestJson(): JSONObject = synchronized(lock) {
        operations[latestOperationId]?.let(::toJsonLocked)
            ?: JSONObject()
                .put("exists", false)
    }

    fun latestPendingCaptureOperationId(): String = synchronized(lock) {
        operations.values
            .toList()
            .asReversed()
            .firstOrNull {
                (it.type == TYPE_CAPTURE_START || it.type == TYPE_CAPTURE_RESTART) &&
                        !isTerminalState(it.state)
            }
            ?.id
            .orEmpty()
    }

    fun completeLatestLaunchForPackage(
        packageName: String,
        appState: String
    ) = synchronized(lock) {
        val latest =
            operations[latestOperationId]
        if (
            latest != null &&
            latest.type == TYPE_LAUNCH &&
            latest.target.equals(
                packageName,
                ignoreCase = true
            )
        ) {
            activeObservedFor =
                latest.id
            if (
                latest.message ==
                    "launch_not_sent"
            ) {
                latest.retryable = false
            }
        }

        val operation = operations.values
            .toList()
            .asReversed()
            .firstOrNull {
                it.type == TYPE_LAUNCH &&
                        it.target.equals(packageName, ignoreCase = true) &&
                        !isTerminalState(it.state)
            }
            ?: return@synchronized

        val now = System.currentTimeMillis()
        operation.state = STATE_COMPLETED
        operation.updatedAtMs = now
        operation.completedAtMs = now
        operation.retryable = false
        operation.message = "APP_STATE_$appState"
    }

    fun failLatestLaunchForPackage(
        packageName: String,
        message: String,
        retryable: Boolean
    ) = synchronized(lock) {
        val operation = operations.values
            .toList()
            .asReversed()
            .firstOrNull {
                it.type == TYPE_LAUNCH &&
                        it.target.equals(packageName, ignoreCase = true) &&
                        !isTerminalState(it.state)
            }
            ?: return@synchronized

        val now = System.currentTimeMillis()
        operation.state = STATE_FAILED
        operation.updatedAtMs = now
        operation.completedAtMs = now
        operation.retryable = retryable
        operation.message = message
    }

    fun failPendingCapture(
        message: String,
        retryable: Boolean
    ) {
        val id = latestPendingCaptureOperationId()
        if (id.isNotBlank()) {
            fail(id, message, retryable)
        }
    }

    fun cancelPendingLaunches(
        message: String = "superseded_by_new_launch"
    ) {
        var completions =
            emptyList<CountDownLatch>()
        synchronized(lock) {
            cancelPendingLaunchesLocked(
                message
            )
            completions =
                allDispatchCompletionsLocked()
        }
        awaitDispatchCompletions(
            completions
        )
    }

    fun commitLaunchSelection(
        operationId: String,
        message: String = "superseded_by_new_launch"
    ): Boolean {
        var completions =
            emptyList<CountDownLatch>()
        val committed =
            synchronized(lock) {
            val operation =
                    operations[operationId]
                        ?: return@synchronized false
            if (
                operation.type !=
                    TYPE_LAUNCH ||
                isTerminalState(
                    operation.state
                )
            ) {
                return@synchronized false
            }
            val requestId =
                launchReceipts
                    .entries
                    .firstOrNull {
                        it.value.operationId ==
                            operationId
                    }
                    ?.key
                    .orEmpty()
            val keepAppOperationId =
                appCommandReceipts[
                    requestId
                ]?.operationId
                    .orEmpty()

            cancelPendingLaunchesExceptLocked(
                operationId,
                message
            )
            cancelPendingAppCommandsExceptLocked(
                keepAppOperationId,
                message,
                requestId
            )
            completions =
                allDispatchCompletionsLocked(
                    keepAppOperationId
                )
            true
            }
        awaitDispatchCompletions(
            completions
        )
        return committed
    }

    private fun cancelPendingLaunchesLocked(
        message: String
    ) {
        operations.values.forEach { operation ->
            if (operation.type == TYPE_LAUNCH &&
                !isTerminalState(operation.state)
            ) {
                cancelOperationStateOnlyLocked(
                    operation,
                    message
                )
                revokeReceiptsForOperationLocked(
                    operation.id,
                    message
                )
            }
        }
    }

    private fun cancelPendingLaunchesExceptLocked(
        keepOperationId: String,
        message: String
    ) {
        operations.values.forEach { operation ->
            if (
                operation.type ==
                    TYPE_LAUNCH &&
                operation.id !=
                    keepOperationId &&
                !isTerminalState(
                    operation.state
                )
            ) {
                cancelOperationStateOnlyLocked(
                    operation,
                    message
                )
            }
        }
    }

    fun cancelPendingAppCommandsExcept(
        keepOperationId: String,
        message: String = "superseded_by_new_content"
    ): List<String> {
        var completions =
            emptyList<CountDownLatch>()
        val cancelled =
            synchronized(lock) {
                cancelPendingAppCommandsExceptLocked(
                    keepOperationId,
                    message
                ).also {
                    completions =
                        allDispatchCompletionsLocked(
                            keepOperationId
                        )
                }
            }
        awaitDispatchCompletions(
            completions
        )
        return cancelled
    }

    fun cancelPendingAppCommandsForTarget(
        target: String,
        message: String
    ): List<String> {
        var completions =
            emptyList<CountDownLatch>()
        val cancelled =
            synchronized(lock) {
                val result =
                    mutableListOf<String>()
                operations.values.forEach { operation ->
                    if (
                        operation.type == TYPE_APP_COMMAND &&
                        operation.target.equals(
                            target,
                            ignoreCase = true
                        ) &&
                        !isTerminalState(operation.state)
                    ) {
                        cancelOperationStateOnlyLocked(
                            operation,
                            message
                        )
                        result.add(operation.id)
                    }
                }
                revokeReceiptsForTargetLocked(
                    target,
                    message
                )
                completions =
                    targetDispatchCompletionsLocked(
                        target
                    )
                result
            }
        awaitDispatchCompletions(
            completions
        )
        return cancelled
    }

    fun cancelPendingAppCommands(
        message: String
    ): List<String> {
        var completions =
            emptyList<CountDownLatch>()
        val cancelled =
            synchronized(lock) {
                cancelPendingAppCommandsExceptLocked(
                    "",
                    message
                ).also {
                    revokeAllContentReceiptsLocked(
                        message
                    )
                    completions =
                        allDispatchCompletionsLocked()
                }
            }
        awaitDispatchCompletions(
            completions
        )
        return cancelled
    }

    private fun cancelPendingAppCommandsExceptLocked(
        keepOperationId: String,
        message: String = "superseded_by_new_content",
        keepRequestId: String = ""
    ): List<String> {
        val cancelled = mutableListOf<String>()
        operations.values.forEach { operation ->
            if (
                operation.type == TYPE_APP_COMMAND &&
                operation.id != keepOperationId &&
                !isTerminalState(operation.state)
            ) {
                cancelOperationStateOnlyLocked(
                    operation,
                    message
                )
                cancelled.add(operation.id)
            }
        }
        revokeReceiptsExceptOperationLocked(
            keepOperationId,
            message,
            keepRequestId
        )
        return cancelled
    }

    fun cancelPendingLaunchForPackage(
        packageName: String,
        message: String = "launch_cancelled_by_stop"
    ) {
        var completions =
            emptyList<CountDownLatch>()
        synchronized(lock) {
            operations.values.forEach { operation ->
                if (
                    operation.type ==
                        TYPE_LAUNCH &&
                    operation.target.equals(
                        packageName,
                        ignoreCase = true
                    ) &&
                    !isTerminalState(
                        operation.state
                    )
                ) {
                    cancelOperationStateOnlyLocked(
                        operation,
                        message
                    )
                }
            }
            revokeReceiptsForTargetLocked(
                packageName,
                message
            )
            completions =
                targetDispatchCompletionsLocked(
                    packageName
                )
        }
        awaitDispatchCompletions(
            completions
        )
    }

    private fun update(
        operationId: String,
        state: String,
        message: String,
        retryable: Boolean,
        details: JSONObject? = null
    ) = synchronized(lock) {
        if (operationId.isBlank()) return@synchronized

        val operation = operations[operationId] ?: return@synchronized
        if (isTerminalState(operation.state)) return@synchronized

        val now = System.currentTimeMillis()
        operation.state = state
        operation.updatedAtMs = now
        operation.retryable = retryable
        operation.message = message.trim()

        if (details != null) {
            operation.detailsJson = details.toString()
        }

        if (isTerminalState(state)) {
            operation.completedAtMs = now
            if (operation.type == TYPE_APP_COMMAND) {
                appCommandDispatchGates[
                    operationId
                ]?.set(DISPATCH_CANCELLED)
            }
        }

    }

    private fun setOperationStateLocked(
        operation: MutableOperation,
        state: String,
        message: String,
        retryable: Boolean,
        detailsJson: String
    ) {
        val now =
            System.currentTimeMillis()
        operation.state =
            state
        operation.updatedAtMs =
            now
        operation.retryable =
            retryable
        operation.message =
            message
        operation.detailsJson =
            detailsJson
        if (isTerminalState(state)) {
            operation.completedAtMs =
                now
            if (
                operation.type ==
                    TYPE_APP_COMMAND
            ) {
                appCommandDispatchGates[
                    operation.id
                ]?.set(
                    DISPATCH_CANCELLED
                )
            }
        }
    }

    private fun lessonAckDetailsJson(
        packageName: String,
        command: String,
        requestId: String,
        ackStatus: String,
        ackMessage: String,
        manualLessonRetry: Boolean
    ): String {
        return "{" +
            "\"packageName\":${jsonString(packageName)}," +
            "\"command\":${jsonString(command)}," +
            "\"requestId\":${jsonString(requestId)}," +
            "\"ackStatus\":${jsonString(ackStatus)}," +
            "\"ackMessage\":${jsonString(ackMessage)}," +
            "\"receiptVersion\":\"1\"," +
            "\"manualLessonRetry\":$manualLessonRetry" +
            "}"
    }

    private fun lessonReplayDetailsJson(
        packageName: String,
        command: String,
        requestId: String,
        originalOperationId: String
    ): String {
        return "{" +
            "\"packageName\":${jsonString(packageName)}," +
            "\"command\":${jsonString(command)}," +
            "\"requestId\":${jsonString(requestId)}," +
            "\"originalOperationId\":" +
                jsonString(originalOperationId) +
                "," +
            "\"manualLessonRetry\":true," +
            "\"receiptVersion\":\"1\"" +
            "}"
    }

    private fun jsonString(
        value: String
    ): String {
        return buildString {
            append('"')
            value.forEach { character ->
                when (character) {
                    '"' ->
                        append("\\\"")
                    '\\' ->
                        append("\\\\")
                    '\b' ->
                        append("\\b")
                    '\u000c' ->
                        append("\\f")
                    '\n' ->
                        append("\\n")
                    '\r' ->
                        append("\\r")
                    '\t' ->
                        append("\\t")
                    else -> {
                        if (
                            character.code <
                                0x20
                        ) {
                            append("\\u")
                            append(
                                character
                                    .code
                                    .toString(16)
                                    .padStart(
                                        4,
                                        '0'
                                    )
                            )
                        } else {
                            append(
                                character
                            )
                        }
                    }
                }
            }
            append('"')
        }
    }

    private fun cancelOperationStateOnlyLocked(
        operation: MutableOperation,
        message: String
    ) {
        if (isTerminalState(operation.state)) {
            return
        }
        val now = System.currentTimeMillis()
        operation.state =
            STATE_CANCELLED
        operation.updatedAtMs = now
        operation.completedAtMs = now
        operation.retryable = false
        operation.message = message
        if (operation.type == TYPE_APP_COMMAND) {
            appCommandDispatchGates[
                operation.id
            ]?.set(DISPATCH_CANCELLED)
        }
    }

    private fun revokeReceiptsForOperationLocked(
        operationId: String,
        message: String
    ) {
        val requestIds =
            linkedSetOf<String>()
        appCommandReceipts.forEach {
                requestId,
                receipt ->
            if (
                receipt.operationId ==
                    operationId
            ) {
                requestIds.add(
                    requestId
                )
            }
        }
        launchReceipts.forEach {
                requestId,
                receipt ->
            if (
                receipt.operationId ==
                    operationId
            ) {
                requestIds.add(
                    requestId
                )
            }
        }
        requestIds.forEach { requestId ->
            revokeContentRequestLocked(
                requestId,
                message
            )
        }
    }

    private fun revokeReceiptsExceptOperationLocked(
        keepOperationId: String,
        message: String,
        keepRequestId: String = ""
    ) {
        val keepRequestIds =
            mutableSetOf<String>()
        if (keepRequestId.isNotBlank()) {
            keepRequestIds.add(
                keepRequestId
            )
        }
        if (keepOperationId.isNotBlank()) {
            appCommandReceipts.forEach {
                    requestId,
                    receipt ->
                if (
                    receipt.operationId ==
                        keepOperationId
                ) {
                    keepRequestIds.add(
                        requestId
                    )
                }
            }
            launchReceipts.forEach {
                    requestId,
                    receipt ->
                if (
                    receipt.operationId ==
                        keepOperationId
                ) {
                    keepRequestIds.add(
                        requestId
                    )
                }
            }
        }

        val requestIds =
            linkedSetOf<String>()
        requestIds.addAll(
            appCommandReceipts.keys
        )
        requestIds.addAll(
            launchReceipts.keys
        )
        requestIds
            .asSequence()
            .filter {
                it !in keepRequestIds
            }
            .toList()
            .forEach { requestId ->
                revokeContentRequestLocked(
                    requestId,
                    message
                )
            }
    }

    private fun revokeReceiptsForTargetLocked(
        target: String,
        message: String
    ) {
        val requestIds =
            linkedSetOf<String>()
        appCommandReceipts.forEach {
                requestId,
                receipt ->
            if (
                receipt.target.equals(
                    target,
                    ignoreCase = true
                )
            ) {
                requestIds.add(
                    requestId
                )
            }
        }
        launchReceipts.forEach {
                requestId,
                receipt ->
            if (
                receipt.target.equals(
                    target,
                    ignoreCase = true
                )
            ) {
                requestIds.add(
                    requestId
                )
            }
        }
        requestIds.forEach { requestId ->
            revokeContentRequestLocked(
                requestId,
                message
            )
        }
    }

    private fun revokeAllContentReceiptsLocked(
        message: String
    ) {
        val requestIds =
            linkedSetOf<String>()
        requestIds.addAll(
            appCommandReceipts.keys
        )
        requestIds.addAll(
            launchReceipts.keys
        )
        requestIds.forEach { requestId ->
            revokeContentRequestLocked(
                requestId,
                message
            )
        }
    }

    private fun revokeContentRequestLocked(
        requestId: String,
        message: String
    ) {
        val appReceipt =
            appCommandReceipts[requestId]
        val launchReceipt =
            launchReceipts[requestId]
        appReceipt?.revoked = true
        launchReceipt?.revoked = true

        listOfNotNull(
            appReceipt?.operationId,
            launchReceipt?.operationId
        )
            .distinct()
            .forEach { operationId ->
                operations[operationId]
                    ?.let { operation ->
                        cancelOperationStateOnlyLocked(
                            operation,
                            message
                        )
                    }
            }
    }

    private fun toJsonLocked(operation: MutableOperation): JSONObject {
        val details = if (operation.detailsJson.isBlank()) {
            JSONObject()
        } else {
            try {
                JSONObject(operation.detailsJson)
            } catch (_: Exception) {
                JSONObject()
            }
        }

        return JSONObject()
            .put("exists", true)
            .put("operationId", operation.id)
            .put("type", operation.type)
            .put("target", operation.target)
            .put("reason", operation.reason)
            .put("state", operation.state)
            .put("accepted", true)
            .put("completed", operation.state == STATE_COMPLETED)
            .put("failed", operation.state == STATE_FAILED)
            .put("cancelled", operation.state == STATE_CANCELLED)
            .put("retryable", operation.retryable)
            .put("message", operation.message)
            .put("acceptedAtMs", operation.acceptedAtMs)
            .put("updatedAtMs", operation.updatedAtMs)
            .put("completedAtMs", operation.completedAtMs)
            .put("details", details)
    }

    private fun pruneLocked() {
        if (operations.size <= MAX_OPERATIONS) return

        val iterator = operations.entries.iterator()
        while (operations.size > MAX_OPERATIONS && iterator.hasNext()) {
            val entry = iterator.next()
            if (
                isTerminalState(
                    entry.value.state
                ) &&
                !appCommandDispatchCompletions
                    .containsKey(entry.key)
            ) {
                appCommandDispatchGates.remove(
                    entry.key
                )
                iterator.remove()
            }
        }

        while (operations.size > MAX_OPERATIONS) {
            val firstKey =
                operations.keys
                    .firstOrNull {
                        !appCommandDispatchCompletions
                            .containsKey(it)
                    }
                    ?: break
            operations.remove(firstKey)
            appCommandDispatchGates.remove(
                firstKey
            )
        }
    }

    private fun pruneContentRequestsLocked(
        nowElapsedMs: Long
    ) {
        var latestRemoved = false
        val appIterator =
            appCommandReceipts.entries.iterator()
        while (appIterator.hasNext()) {
            val entry = appIterator.next()
            if (
                entry.value.expiresAtElapsedMs <=
                    nowElapsedMs
            ) {
                if (
                    entry.key ==
                        latestAppCommandRequestId
                ) {
                    latestRemoved = true
                }
                appIterator.remove()
            }
        }
        if (
            latestRemoved &&
            !appCommandReceipts.containsKey(
                latestAppCommandRequestId
            )
        ) {
            latestAppCommandRequestId = ""
        }

        val launchIterator =
            launchReceipts.entries.iterator()
        while (launchIterator.hasNext()) {
            if (
                launchIterator.next()
                    .value
                    .expiresAtElapsedMs <=
                    nowElapsedMs
            ) {
                launchIterator.remove()
            }
        }
    }

    private fun trimContentReceiptsLocked() {
        while (
            appCommandReceipts.size >
                MAX_CONTENT_REQUESTS
        ) {
            val oldest =
                appCommandReceipts
                    .keys
                    .firstOrNull()
                    ?: break
            appCommandReceipts.remove(oldest)
            if (
                oldest ==
                    latestAppCommandRequestId
            ) {
                latestAppCommandRequestId = ""
            }
        }

        while (
            launchReceipts.size >
                MAX_CONTENT_REQUESTS
        ) {
            val oldest =
                launchReceipts
                    .keys
                    .firstOrNull()
                    ?: break
            launchReceipts.remove(oldest)
        }
    }

    private fun isTerminalState(state: String): Boolean {
        return state == STATE_COMPLETED ||
                state == STATE_FAILED ||
                state == STATE_CANCELLED
    }
}