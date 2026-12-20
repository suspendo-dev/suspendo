package dev.suspendo.console

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * One opt-in typed result peek registration (design notes D25 surface 4,
 * issue #299): the `(stepName, KSerializer)` pair the Run detail page serves
 * through `Suspendo.readStepResult` — a completed step's recorded payload
 * decoded under the D23/D7 codec rules verbatim (default `JsonStepCodec`),
 * rendered as text on the owning step's row. A step without a registration
 * stays payload-less: the console never reads a recorded payload raw (a
 * codec, not an HTML page, defines what a payload means). Drift is honest: a
 * payload that no longer decodes under the registered serializer fails with
 * `PayloadDecodeException`, and the detail page renders that message as the
 * row's result — the observable the D10 v2 replay-time schema-mismatch
 * counter counts.
 *
 * ```
 * install(SuspendoConsole) {
 *     journal = PostgresJournal(dataSource)
 *     stepPeeks += StepResultPeek.of<ChargeResult>("charge")
 * }
 * ```
 */
public class StepResultPeek(
    /** The step name exactly as the workflow body declared it. */
    public val stepName: String,

    /**
     * The serializer the recorded payload decodes through — the host's own
     * step-result type, the same one the workflow body's `step<T>` used.
     */
    public val serializer: KSerializer<*>,
) {
    public companion object {
        /** The reified registration: the serializer resolves from [T]. */
        public inline fun <reified T> of(stepName: String): StepResultPeek =
            StepResultPeek(stepName, serializer<T>())
    }
}
