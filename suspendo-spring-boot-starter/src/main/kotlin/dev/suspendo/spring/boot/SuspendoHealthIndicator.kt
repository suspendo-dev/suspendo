package dev.suspendo.spring.boot

import dev.suspendo.spring.SuspendoHealth
import org.springframework.boot.actuate.health.Health
import org.springframework.boot.actuate.health.HealthIndicator

/**
 * Boot [HealthIndicator] for Suspendo (issue #50): UP when the journal
 * answers the lightweight liveness read and the workers are running; DOWN
 * with details (journal unreachable / workers stopped) otherwise.
 *
 * The check lives in plain-Spring [SuspendoHealth] (no Boot dependency) —
 * this class only maps its [SuspendoHealth.State] onto actuator's [Health],
 * keeping the Boot-specific surface one translation thin. Wired by
 * [SuspendoAutoConfiguration] under
 * `@ConditionalOnClass(HealthIndicator)` — the bean backs off when actuator
 * is not on the classpath, since without actuator there is no health endpoint
 * to serve and the starter does not force the jar on consumers.
 */
public class SuspendoHealthIndicator(private val suspendoHealth: SuspendoHealth) : HealthIndicator {

    /** Maps [SuspendoHealth.check] onto actuator [Health], details carried as-is. */
    override fun health(): Health {
        val state = suspendoHealth.check()
        val builder = if (state.up) Health.up() else Health.down()
        state.details.forEach { (key, value) -> builder.withDetail(key, value) }
        // PIT (issue #203): the surviving mutant is the compiler-generated null-check
        // intrinsic on the builder — Health.up()/down() are never null, equivalent.
        return builder.build()
    }
}
