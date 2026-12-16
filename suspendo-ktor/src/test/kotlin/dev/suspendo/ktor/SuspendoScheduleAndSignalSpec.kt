package dev.suspendo.ktor

import io.kotest.matchers.types.shouldBeInstanceOf
import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import dev.suspendo.core.Suspendo as CoreSuspendo

class SuspendoScheduleAndSignalSpec : FunSpec({

    test("schedules and signals blocks default to absent and leave no poller jobs") {
        val config = SuspendoConfig()
        config.schedules shouldBe null
        config.signals shouldBe null

        val app = TestApplication { application { install(Suspendo) { journal = NoOpJournal } } }
        try {
            runBlocking { app.start() }
            app.application.attributes.getOrNull(SuspendoSchedulePollerJobKey) shouldBe null
            app.application.attributes.getOrNull(SuspendoSignalPollerJobKey) shouldBe null
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("schedules block fails fast on incapable journal, duplicate ids, or missing handler") {
        fun startWith(configure: SuspendoConfig.() -> Unit) {
            val app = TestApplication { application { install(Suspendo) { configure() } } }
            try {
                runBlocking { app.start() }
            } finally {
                runBlocking { app.stop() }
            }
        }
        val spec = ScheduleSpec(ScheduleId("s1"), ScheduleTrigger.Cron("0 * * * *"))
        shouldThrow<IllegalStateException> {
            startWith { journal = NoOpJournal; schedules { schedule(spec) { } } }
        }
        shouldThrow<IllegalArgumentException> {
            startWith { journal = InMemoryJournal(); schedules { specs += spec; specs += spec; handlers[spec.id] = { } } }
        }
        shouldThrow<IllegalArgumentException> {
            startWith { journal = InMemoryJournal(); schedules { specs += spec } }
        }
    }

    test("schedules block reconciles specs, fires due runs, isolates errors, and cancels before drain") {
        val journal = InMemoryJournal()
        val fired = CompletableDeferred<Instant>()
        val dueAt = Instant.now().minusSeconds(5)
        val failSpec = ScheduleSpec(ScheduleId("a-fail"), ScheduleTrigger.OneShot(dueAt.minusSeconds(1)))
        val okSpec = ScheduleSpec(ScheduleId("b-ok"), ScheduleTrigger.OneShot(dueAt))
        var activeBeforeStop: Boolean? = null
        var activeAfterPlugin: Boolean? = null

        val app = TestApplication {
            application {
                monitor.subscribe(ApplicationStopping) {
                    activeBeforeStop = attributes.getOrNull(SuspendoSchedulePollerJobKey)?.isActive
                }
                install(Suspendo) {
                    this.journal = journal
                    schedules {
                        scanInterval = 20.milliseconds
                        schedule(failSpec) { error("boom") }
                        schedule(okSpec) { scheduledAt ->
                            step("ran") { "yes" }
                            fired.complete(scheduledAt)
                        }
                    }
                }
                monitor.subscribe(ApplicationStopping) {
                    activeAfterPlugin = attributes.getOrNull(SuspendoSchedulePollerJobKey)?.isActive
                }
            }
        }
        try {
            runBlocking { app.start() }
            val application = app.application
            runBlocking { withTimeout(10.seconds) { fired.await() } }
            journal.lookupSchedule(okSpec.id)?.status shouldBe ScheduleStatus.COMPLETED
            application.attributes[SuspendoSchedulePollerJobKey].isActive shouldBe true

            runBlocking { app.stop() }
            activeBeforeStop shouldBe true
            activeAfterPlugin shouldBe false
            application.attributes[SuspendoDrainResultKey] shouldBe DrainResult.Drained
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("signals block fails fast without capability or resume, wakes due waits, and cancels before drain") {
        val noCapApp = TestApplication {
            application { install(Suspendo) { journal = NoOpJournal; signals { resume = { } } } }
        }
        try {
            shouldThrow<IllegalStateException> { runBlocking { noCapApp.start() } }
        } finally {
            runBlocking { noCapApp.stop() }
        }

        val journal = InMemoryJournal()
        val wfId = WorkflowId("wf-sig")
        runBlocking {
            journal.resolveOrRegisterWait(SignalWaitRef(wfId, "approval"), "approval", deadline = null, now = Instant.now())
            CoreSuspendo.sendSignal(journal, wfId, "approval", "approved")
        }
        val resumed = CompletableDeferred<SignalWaitRecord>()
        var activeBeforeStop: Boolean? = null
        var activeAfterPlugin: Boolean? = null

        val app = TestApplication {
            application {
                monitor.subscribe(ApplicationStopping) {
                    activeBeforeStop = attributes.getOrNull(SuspendoSignalPollerJobKey)?.isActive
                }
                install(Suspendo) {
                    this.journal = journal
                    signals {
                        scanInterval = 1.hours
                        resume = { wait ->
                            CoreSuspendo.workflow(wait.ref.workflowId, journal) {
                                val decision = awaitSignal<String>("approval")
                                step("after-signal") { decision }
                            }
                            resumed.complete(wait)
                        }
                    }
                }
                monitor.subscribe(ApplicationStopping) {
                    activeAfterPlugin = attributes.getOrNull(SuspendoSignalPollerJobKey)?.isActive
                }
            }
        }
        try {
            runBlocking { app.start() }
            val application = app.application
            val delivered = runBlocking { withTimeout(10.seconds) { resumed.await() } }
            delivered.ref shouldBe SignalWaitRef(wfId, "approval")
            journal
                .lookup(StepRef(wfId, "after-signal"))
                .shouldBeInstanceOf<StepOutcome.Completed>()
                .payload shouldBe "approved"

            runBlocking { app.stop() }
            activeBeforeStop shouldBe true
            activeAfterPlugin shouldBe false
            application.attributes[SuspendoDrainResultKey] shouldBe DrainResult.Drained
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("admin schedule routes support list, pause, resume, 404, 409, and 501 when unsupported") {
        val journal = InMemoryJournal()
        val spec = ScheduleSpec(ScheduleId("nightly"), ScheduleTrigger.Cron("0 3 * * *"))
        runBlocking { CoreSuspendo.applySchedules(journal, listOf(spec)) }

        val app = TestApplication {
            application {
                install(Suspendo) {
                    this.journal = journal
                    admin { }
                }
            }
        }
        try {
            runBlocking { app.start() }
            val listResp = app.client.get("/admin/schedules")
            listResp.status.value shouldBe 200
            val items = Json.parseToJsonElement(listResp.bodyAsText()).jsonArray
            items.size shouldBe 1
            items.single().jsonObject["scheduleId"]?.jsonPrimitive?.content shouldBe "nightly"
            items.single().jsonObject["status"]?.jsonPrimitive?.content shouldBe "ACTIVE"

            app.client.post("/admin/schedules/nightly/pause").status.value shouldBe 202
            app.client.post("/admin/schedules/nightly/pause").status.value shouldBe 409
            app.client.post("/admin/schedules/missing/pause").status.value shouldBe 404

            app.client.post("/admin/schedules/nightly/resume").status.value shouldBe 202
            app.client.post("/admin/schedules/nightly/resume").status.value shouldBe 409
            app.client.post("/admin/schedules/missing/resume").status.value shouldBe 404

            // Trigger on-demand: 202 Accepted, then 409 under OverlapPolicy.SKIP while active run is RUNNING
            val triggerResp = app.client.post("/admin/schedules/nightly/trigger")
            triggerResp.status.value shouldBe 202
            val triggeredJson = Json.parseToJsonElement(triggerResp.bodyAsText()).jsonObject
            triggeredJson["scheduleId"]?.jsonPrimitive?.content shouldBe "nightly"
            triggeredJson["action"]?.jsonPrimitive?.content shouldBe "trigger"
            triggeredJson["status"]?.jsonPrimitive?.content shouldBe "triggered"
            val triggeredWfId = WorkflowId(triggeredJson["workflowId"]!!.jsonPrimitive.content)

            val skipResp = app.client.post("/admin/schedules/nightly/trigger")
            skipResp.status.value shouldBe 409
            skipResp.bodyAsText() shouldContain "SKIP"

            // Finish active run, pre-backfill next tick -> AlreadyTriggered returns 409
            runBlocking {
                journal.finishScheduledRun(triggeredWfId, completed = true)
                val nextDue = journal.lookupSchedule(spec.id)!!.nextDueAt!!
                journal.backfillSchedule(spec.id, nextDue, nextDue)
            }
            app.client.post("/admin/schedules/nightly/trigger").status.value shouldBe 409

            // Paused -> 409; missing -> 404
            app.client.post("/admin/schedules/nightly/pause").status.value shouldBe 202
            app.client.post("/admin/schedules/nightly/trigger").status.value shouldBe 409
            app.client.post("/admin/schedules/missing/trigger").status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }

        class ListingOnlyJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
            Journal by delegate, RunListing by delegate

        val noSchedulesApp = TestApplication {
            application {
                install(Suspendo) {
                    this.journal = ListingOnlyJournal()
                    admin { }
                }
            }
        }
        try {
            runBlocking { noSchedulesApp.start() }
            val list501 = noSchedulesApp.client.get("/admin/schedules")
            list501.status.value shouldBe 501
            list501.bodyAsText() shouldContain "ScheduleJournal"
            noSchedulesApp.client.post("/admin/schedules/nightly/pause").status.value shouldBe 501
            noSchedulesApp.client.post("/admin/schedules/nightly/resume").status.value shouldBe 501
            val trigger501 = noSchedulesApp.client.post("/admin/schedules/nightly/trigger")
            trigger501.status.value shouldBe 501
            trigger501.bodyAsText() shouldContain "ScheduleJournal"
        } finally {
            runBlocking { noSchedulesApp.stop() }
        }
    }

    test("admin schedule trigger starts the registered Ktor schedules handler immediately and enforces SKIP") {
        val journal = InMemoryJournal()
        val spec = ScheduleSpec(ScheduleId("manual-job"), ScheduleTrigger.Cron("0 0 1 1 *"))
        val started = CompletableDeferred<Instant>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()

        val app = TestApplication {
            application {
                install(Suspendo) {
                    this.journal = journal
                    admin { }
                    schedules {
                        scanInterval = 1.hours
                        schedule(spec) { scheduledAt ->
                            started.complete(scheduledAt)
                            release.await()
                            step("ran-on-demand") { "ok" }
                            finished.complete(Unit)
                        }
                    }
                }
            }
        }
        try {
            runBlocking { app.start() }
            val expectedDue = runBlocking { journal.lookupSchedule(spec.id)!!.nextDueAt!! }
            val resp = app.client.post("/admin/schedules/manual-job/trigger")
            resp.status.value shouldBe 202
            val executedAt = runBlocking { withTimeout(10.seconds) { started.await() } }
            executedAt shouldBe expectedDue

            // While handler is in-flight, repeat trigger returns 409 under OverlapPolicy.SKIP
            val conflict = app.client.post("/admin/schedules/manual-job/trigger")
            conflict.status.value shouldBe 409
            conflict.bodyAsText() shouldContain "SKIP"

            release.complete(Unit)
            runBlocking { withTimeout(10.seconds) { finished.await() } }
            val wfId = Json.parseToJsonElement(resp.bodyAsText()).jsonObject["workflowId"]!!.jsonPrimitive.content
            runBlocking { journal.lookup(StepRef(WorkflowId(wfId), "ran-on-demand")) }
                .shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "ok"
        } finally {
            release.complete(Unit)
            runBlocking { app.stop() }
        }
    }
})
