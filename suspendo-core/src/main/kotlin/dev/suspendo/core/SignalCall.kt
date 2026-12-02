package dev.suspendo.core

import kotlinx.serialization.KSerializer
import java.time.Instant
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toJavaDuration

/** Internal parameter object bundling a signal-wait request for [WorkflowContext.resolveSignalWait]. */
@PublishedApi
internal data class SignalCall<T>(
    val waitName: String,
    val signalName: String,
    val deadline: Instant?,
    val allowTimeout: Boolean,
    val serializer: KSerializer<T>,
    val codec: StepCodec,
)

/** Converts a relative signal [timeout] to an absolute deadline using [clock]; rejects negative timeouts. */
@PublishedApi
internal fun computeSignalDeadline(clock: Clock, timeout: KotlinDuration): Instant? {
    require(!timeout.isNegative()) { "awaitSignalOrNull timeout must not be negative, got $timeout" }
    return if (timeout.isInfinite()) null else clock.now().plus(timeout.toJavaDuration())
}

/**
 * Executes the D17 signal-wait state machine against [journal]:
 * resolves a pending signal, transitions an elapsed wait to `TIMED_OUT`,
 * or throws [WorkflowYieldedException] with [YieldReason.Signal].
 */
internal suspend fun <T> SignalCall<T>.execute(
    workflowId: WorkflowId,
    journal: Journal,
    clock: Clock,
): T? {
    require(waitName.isNotBlank()) { "signal wait name must not be blank" }
    require(signalName.isNotBlank()) { "signalName must not be blank" }
    val signalJournal = journal as? SignalJournal
        ?: throw UnsupportedOperationException(
            "Journal backend ${journal::class.qualifiedName} does not implement SignalJournal; " +
                "cannot await signal '$signalName' at wait '$waitName'",
        )
    val ref = SignalWaitRef(workflowId, waitName)
    val record = signalJournal.resolveOrRegisterWait(
        ref = ref,
        signalName = signalName,
        deadline = deadline,
        now = clock.now(),
    )
    return when (record.status) {
        SignalWaitStatus.WAITING -> throw WorkflowYieldedException(
            workflowId = workflowId,
            reason = YieldReason.Signal(ref, record.signalName),
        )
        SignalWaitStatus.TIMED_OUT -> {
            check(allowTimeout) {
                "Signal wait '$waitName' for workflow '$workflowId' already timed out; " +
                    "use awaitSignalOrNull to read timed-out waits"
            }
            null
        }
        SignalWaitStatus.RESOLVED -> decodePayload(record.resolvedPayload)
    }
}

private fun <T> SignalCall<T>.decodePayload(payload: String?): T? {
    if (payload != null) {
        return codec.decode(payload, serializer)
    }
    if (serializer.descriptor.isNullable) {
        return null
    }
    throw PayloadDecodeException(
        "Signal wait '$waitName' resolved with null payload, expected non-nullable ${serializer.descriptor.serialName}",
        IllegalStateException("null signal payload for wait '$waitName'"),
    )
}
