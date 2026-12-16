package dev.suspendo.spring

import dev.suspendo.core.SchemaMismatchPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.springframework.beans.factory.annotation.Value

/**
 * Slice-1 settings of the Spring integration: worker count and shutdown drain
 * timeout.
 *
 * Binding story (deliberately honest for slice 1): this is a plain bean, not
 * a Boot `@ConfigurationProperties` POJO — the binding annotation lives in
 * spring-boot, which this module does not depend on. When Spring instantiates
 * the bean (component scan or `registerBean(SuspendoSettings::class.java)`
 * without a supplier), the [Value] placeholders resolve from the environment
 * with the defaults shown below. Constructing it directly
 * (`SuspendoSettings(workers = 4, drainTimeoutMillis = 30_000)`) works too.
 * Boot `@ConfigurationProperties("suspendo")` binding (duration styles and
 * all) arrives with the Spring Boot autoconfiguration slice.
 */
public class SuspendoSettings(
    /**
     * Number of placeholder worker coroutines the lifecycle starts — the
     * hosts start no adoption loop today: these coroutines poll a stub that
     * always reports "no work", so no orphaned run is adopted by the
     * lifecycle itself; a host that wants crash recovery runs `PostgresWorker`
     * (`suspendo-postgres`) itself, as the examples do. `workers` currently
     * sizes only these placeholder coroutines and the shutdown drain. The
     * `suspendo.workers` property, 4 by default.
     */
    // @param: use-site target: without it Kotlin also propagates @Value to
    // the backing fields, and Spring's field injection would silently
    // overwrite instance-supplier-created values with placeholder defaults.
    @param:Value("\${suspendo.workers:4}")
    public val workers: Int,

    /**
     * Upper bound for the shutdown drain, in milliseconds (see
     * [SuspendoLifecycle] for the phase interplay with a web server); the
     * `suspendo.drain-timeout-millis` property, 30000 by default.
     */
    @param:Value("\${suspendo.drain-timeout-millis:30000}")
    public val drainTimeoutMillis: Long,

    /**
     * The replay-time schema-mismatch policy (design notes D10 v2) a host
     * passes to `Suspendo.workflow`'s `schemaMismatchPolicy` knob at its own
     * call sites — the hosts run no invocations through this module, so the
     * setting is a wiring knob, not an engine override. The
     * `suspendo.schema-mismatch-policy` property, [SchemaMismatchPolicy.WARN_AND_CONTINUE]
     * by default; the value is the enum name (`WARN_AND_CONTINUE`,
     * `FAIL_FAST`, or `IGNORE`) — anything else fails the placeholder
     * resolution at startup.
     */
    @param:Value("\${suspendo.schema-mismatch-policy:WARN_AND_CONTINUE}")
    public val schemaMismatchPolicy: SchemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE,
) {

    init {
        require(workers > 0) { "Suspendo `workers` must be positive, got $workers" }
        require(drainTimeoutMillis > 0) {
            "Suspendo `drain-timeout-millis` must be positive, got $drainTimeoutMillis"
        }
    }

    /** [drainTimeoutMillis] as a [Duration] — the unit the worker host consumes. */
    public val drainTimeout: Duration
        get() = drainTimeoutMillis.milliseconds
}
