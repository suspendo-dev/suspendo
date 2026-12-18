package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.spring.SuspendoQueueSpecs
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerResponse

/**
 * Opt-in Spring Boot autoconfiguration for Suspendo's **admin endpoints** —
 * the Boot counterpart of the Ktor `admin { ... }` routes: the read slice
 * (issue #293 — the run listing, the run detail, the run snapshot, the queue
 * views, and the retention dry-run count, served by [SuspendoAdminRoutes])
 * and the write slice (issue #294 — run retry / kill, queue item requeue /
 * dead-letter, and the bounded retention prune, served by
 * [SuspendoAdminWriteRoutes]), mounted under
 * [SuspendoProperties.Admin.basePath] (default `/admin`) as ONE
 * [RouterFunction] bean. This class only installs it into the application
 * context.
 *
 * **Conditions** (all three must hold):
 * - a [Journal] bean exists (same posture as [SuspendoAutoConfiguration] —
 *   an application that does not use suspendo gets nothing);
 * - `org.springframework.web.servlet.function.RouterFunction` is on the
 *   classpath (`@ConditionalOnClass` by name, the
 *   [SuspendoAutoConfiguration.suspendoHealthIndicator] pattern —
 *   spring-webmvc is `compileOnly` here, and without a servlet web stack
 *   there is no dispatcher to serve a `RouterFunction`, so the starter never
 *   forces the jar on consumers);
 * - `suspendo.admin.enabled=true` is set (disabled by default — the
 *   security-first opt-in mirrors the Ktor `admin { ... }` block: an
 *   operator enables the endpoints deliberately and fronts them with their
 *   usual auth).
 *
 * The registered [RouterFunction] is deliberately **not**
 * `@ConditionalOnMissingBean`-guarded: a functional MVC application may
 * declare any number of `RouterFunction` beans and the dispatcher serves
 * them all — the user's own routers never compete with this one, and the
 * user may still override [SuspendoProperties] to move the mount point.
 */
@AutoConfiguration(after = [SuspendoAutoConfiguration::class])
@ConditionalOnBean(Journal::class)
@ConditionalOnClass(name = ["org.springframework.web.servlet.function.RouterFunction"])
@ConditionalOnProperty(prefix = "suspendo.admin", name = ["enabled"], havingValue = "true", matchIfMissing = false)
@EnableConfigurationProperties(SuspendoProperties::class)
public class SuspendoAdminAutoConfiguration {

    /**
     * The admin endpoints as one functional MVC [RouterFunction<ServerResponse>],
     * built over the application's [Journal] bean and the (optional)
     * [SuspendoQueueSpecs] bean — the queue endpoints' spec domain, exactly as
     * the Ktor plugin takes its queues from the configured specs. The read and
     * write route classes compose into this single bean, so the
     * `suspendo.admin.enabled` gate covers both — the endpoints exist only
     * under the gate.
     */
    @Bean
    public fun suspendoAdminRouter(
        journal: Journal,
        queueSpecs: ObjectProvider<SuspendoQueueSpecs>,
        properties: SuspendoProperties,
    ): RouterFunction<ServerResponse> = SuspendoAdminRoutes(
        basePath = properties.admin.basePath,
        journal = journal,
        queueSpecs = queueSpecs.stream().toList().flatMap { it.specs },
    ).router()
        .and(SuspendoAdminWriteRoutes(basePath = properties.admin.basePath, journal = journal).router())
}
