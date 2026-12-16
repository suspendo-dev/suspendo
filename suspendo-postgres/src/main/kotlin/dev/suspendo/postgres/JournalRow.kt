package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.Base64

/** Name of the journal table created by [JOURNAL_DDL_RESOURCE]. */
internal const val TABLE_NAME: String = "suspendo_step_journal"

/** The jsonb key this journal wraps payloads Postgres cannot store as `jsonb` under (D13 amendment, issue #173). */
internal const val RAW_PAYLOAD_WRAPPER_KEY: String = "dev.suspendo.raw.v1"

private val SELECT_OUTCOME = """
    SELECT status, payload, error_message, retryable, attempt, schema_hash
    FROM $TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

/**
 * One row of the step journal mapped positionally out of JDBC, so the protocol
 * mapping in [toOutcome] is unit-testable without a database.
 */
internal data class JournalRow(
    val status: String?,
    val payload: String?,
    val errorMessage: String?,
    val retryable: Boolean?,
    val attempt: Int = 1,
    val schemaHash: String? = null,
) {
    /**
     * Maps the stored row to the core protocol outcome. A RUNNING row has no
     * outcome yet; an unknown status means the row was written by something
     * other than this journal and fails loudly (corrupt-journal guard). The
     * completed payload is unwrapped (issue #173; every payload read unwraps
     * since #191) so every path returning a step payload answers the exact
     * string the body completed. A NULL `schema_hash` is a pre-V12 row
     * (D10 v2): the completion carries no schema identity.
     */
    internal fun toOutcome(): StepOutcome? = when (status) {
        StepStatus.COMPLETED.name -> StepOutcome.Completed(payload?.let(::unwrapRawPayload), schemaHash)
        StepStatus.FAILED.name -> StepOutcome.Failed(errorMessage, retryable == true, attempt)
        StepStatus.RUNNING.name -> null
        else -> error("corrupt journal row: unknown status '$status'")
    }
}

/**
 * Wraps a payload Postgres cannot store as `jsonb` (not valid JSON, or text
 * containing U+0000 — issue #173) losslessly: the base64 of the payload's
 * UTF-8 bytes under a single reserved key. Every read unwraps it via
 * [unwrapRawPayload], so the round trip returns the exact string. One
 * theoretical ambiguity, accepted by design: a user payload that is itself
 * exactly this wrapper document (a single `dev.suspendo.raw.v1` member holding
 * valid base64) cannot be distinguished from a wrapped payload and is
 * unwrapped on read.
 */
internal fun wrapRawPayload(payload: String): String =
    "{\"$RAW_PAYLOAD_WRAPPER_KEY\":\"${Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))}\"}"

/**
 * Returns [stored] with this journal's wrapper ([wrapRawPayload]) removed —
 * the exact string the step completed — or [stored] unchanged when it is not
 * a wrapper. Payloads Postgres accepted as `jsonb` are stored unwrapped and
 * pass through untouched.
 */
internal fun unwrapRawPayload(stored: String): String {
    val encoded = stored.wrappedBase64() ?: return stored
    return String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
}

/** RFC 4648 basic base64 only — foreign text under the wrapper key is left untouched. */
private val BASE64_SHAPE = Regex("(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?")

private const val WRAPPER_SUFFIX = "\"}"

/** jsonb renders the wrapper with a space after the member colon; the journal also reads back its own compact form. */
private val WRAPPER_PREFIXES = listOf("{\"$RAW_PAYLOAD_WRAPPER_KEY\": \"", "{\"$RAW_PAYLOAD_WRAPPER_KEY\":\"")

/** The base64 body when [stored] is exactly the wrapper document this journal writes, or `null` for any other text. */
private fun String.wrappedBase64(): String? {
    if (!endsWith(WRAPPER_SUFFIX)) return null
    for (prefix in WRAPPER_PREFIXES) {
        if (startsWith(prefix)) {
            return removePrefix(prefix).removeSuffix(WRAPPER_SUFFIX)
                .takeIf { encoded -> BASE64_SHAPE.matches(encoded) }
        }
    }
    return null
}

/** Reads the journal row for [ref], or `null` when no row is recorded. */
internal fun readOutcome(connection: Connection, ref: StepRef): JournalRow? =
    connection.prepareStatement(SELECT_OUTCOME).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.executeQuery().use { rows ->
            if (rows.next()) rows.toJournalRow() else null
        }
    }

internal fun ResultSet.toJournalRow(): JournalRow = JournalRow(
    status = getString("status"),
    payload = getString("payload"),
    errorMessage = getString("error_message"),
    retryable = getObject("retryable") as Boolean?,
    attempt = getInt("attempt"),
    schemaHash = getString("schema_hash"),
)

internal fun ResultSet.toClaimedRun(): ClaimedRun = ClaimedRun(
    workflowId = WorkflowId(getString("workflow_id")),
    stepName = getString("step_name"),
    attempt = getInt("attempt"),
    leasedBy = WorkerId(getString("leased_by")),
    leaseUntil = getObject("lease_until", OffsetDateTime::class.java).toInstant(),
)
