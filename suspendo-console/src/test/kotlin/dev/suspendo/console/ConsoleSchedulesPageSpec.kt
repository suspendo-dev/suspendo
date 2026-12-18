package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.server.testing.TestApplication
import java.time.Instant

/**
 * The console's schedules page (issue #301, design notes D25 slice 5): the
 * list (status, next-due, last-fired, active run), the pause/resume/trigger
 * forms with every typed outcome rendered, and backfill over
 * `ScheduleJournal.backfillSchedule` — the window inputs validated before the
 * journal is consulted (invalid windows leave zero side effects), bounds
 * overrides exposed, the claimed ticks rendered. The capable journal is the
 * testkit [InMemoryJournal] (it implements `ScheduleJournal`); a synthetic
 * listing-only journal drives the capability gate.
 */
class ConsoleSchedulesPageSpec : FunSpec({

    val now = Instant.parse("2026-12-01T00:00:00Z")

    fun consoleApp(journal: Journal): TestApplication = TestApplication {
        application {
            suspendoConsoleRoutes(
                ConsoleContext(
                    basePath = "/console",
                    journal = journal,
                    pageSize = 50,
                    pages = defaultConsolePages,
                ),
            )
        }
    }

    suspend fun postForm(app: TestApplication, path: String, vararg fields: Pair<String, String>): HttpResponse =
        app.client.post(path) {
            setBody(
                FormDataContent(
                    Parameters.build { fields.forEach { (name, value) -> append(name, value) } },
                ),
            )
        }

    /** The flash on a post's 303 redirect, read back off the followed GET. */
    suspend fun postFlash(app: TestApplication, path: String, vararg fields: Pair<String, String>): String {
        val response = postForm(app, path, *fields)
        response.status.value shouldBe 303
        val location = response.headers[HttpHeaders.Location]!!
        location.startsWith("/console/schedules?flash=") shouldBe true
        return app.client.get(location).bodyAsText()
    }

    suspend fun InMemoryJournal.seedHourly(id: String = "hourly"): Instant =
        upsertSchedule(ScheduleSpec(ScheduleId(id), ScheduleTrigger.Cron("0 * * * *")), now).nextDueAt!!

    test("the list renders the seeded schedules' status, next-due, last-fired, and active run") {
        val journal = InMemoryJournal()
        journal.seedHourly()
        val firedAt = now.plusSeconds(3600)
        journal.triggerSchedule(ScheduleId("hourly"), firedAt)
        journal.upsertSchedule(ScheduleSpec(ScheduleId("nightly"), ScheduleTrigger.OneShot(now)), now)
        journal.pauseSchedule(ScheduleId("nightly"))
        // The trigger advanced the row: nextDueAt 02:00, lastFiredAt 01:00, active run claimed.
        val record = journal.lookupSchedule(ScheduleId("hourly"))!!

        val html = consoleApp(journal).client.get("/console/schedules").bodyAsText()
        html shouldContain "hourly"
        html shouldContain "cron '0 * * * *'"
        html shouldContain "<td>${record.spec.zone.id}</td>" // ZoneOffset.UTC's ISO id is "Z"
        html shouldContain "<td>${ScheduleStatus.ACTIVE.name}</td>"
        html shouldContain "<td>${record.nextDueAt}</td>"
        html shouldContain "<td>${record.lastFiredAt}</td>"
        html shouldContain "<td>${record.activeWorkflowId!!.value}</td>"
        html shouldContain "<td>${record.spec.overlap.name}</td>"
        html shouldContain "nightly"
        html shouldContain "one-shot at $now"
        html shouldContain "<td>${ScheduleStatus.PAUSED.name}</td>"
    }

    test("the list renders an empty journal as an empty state") {
        consoleApp(InMemoryJournal()).client.get("/console/schedules").bodyAsText() shouldContain
            "No schedules persisted."
    }

    test("pause and resume render the applied outcomes") {
        val journal = InMemoryJournal()
        journal.seedHourly()
        val app = consoleApp(journal)

        postFlash(app, "/console/schedules", "action" to "pause", "scheduleId" to "hourly") shouldContain
            "Schedule 'hourly' paused."
        journal.lookupSchedule(ScheduleId("hourly"))?.status shouldBe ScheduleStatus.PAUSED

        postFlash(app, "/console/schedules", "action" to "resume", "scheduleId" to "hourly") shouldContain
            "Schedule 'hourly' resumed."
        journal.lookupSchedule(ScheduleId("hourly"))?.status shouldBe ScheduleStatus.ACTIVE
    }

    test("pause and resume render the wrong-status refusal and not-found for unknown ids") {
        val journal = InMemoryJournal()
        journal.seedHourly()
        val app = consoleApp(journal)

        postFlash(app, "/console/schedules", "action" to "resume", "scheduleId" to "hourly") shouldContain
            "Schedule 'hourly' cannot transition via resume from its current status."
        postFlash(app, "/console/schedules", "action" to "pause", "scheduleId" to "ghost") shouldContain
            "No schedule with id 'ghost' — nothing was changed."
        postFlash(app, "/console/schedules", "action" to "resume", "scheduleId" to "ghost") shouldContain
            "No schedule with id 'ghost' — nothing was changed."
    }

    test("trigger renders the claimed tick with its workflow id and scheduledAt") {
        val journal = InMemoryJournal()
        val nextDue = journal.seedHourly()
        val app = consoleApp(journal)

        postFlash(app, "/console/schedules", "action" to "trigger", "scheduleId" to "hourly") shouldContain
            "Schedule 'hourly' triggered — run 'schedule:hourly:${nextDue.epochSecond}' claimed " +
            "for $nextDue."
        val record = journal.lookupSchedule(ScheduleId("hourly"))!!
        record.lastFiredAt.shouldNotBeNull()
        record.activeWorkflowId!!.value shouldBe "schedule:hourly:${nextDue.epochSecond}"
    }

    test("trigger renders every typed refusal") {
        val journal = InMemoryJournal()
        val nextDue = journal.seedHourly()
        val app = consoleApp(journal)

        journal.upsertSchedule(ScheduleSpec(ScheduleId("nightly"), ScheduleTrigger.Cron("0 2 * * *")), now)
        journal.pauseSchedule(ScheduleId("nightly"))
        postFlash(app, "/console/schedules", "action" to "trigger", "scheduleId" to "nightly") shouldContain
            "Schedule 'nightly' cannot be triggered from status PAUSED."

        // OverlapSkipped: the first trigger's run is still RUNNING (SKIP policy).
        postFlash(app, "/console/schedules", "action" to "trigger", "scheduleId" to "hourly") shouldContain "triggered —"
        postFlash(app, "/console/schedules", "action" to "trigger", "scheduleId" to "hourly") shouldContain
            "Schedule 'hourly' already has active run 'schedule:hourly:${nextDue.epochSecond}' " +
            "(overlap policy SKIP)."

        // AlreadyTriggered: a prior backfill claimed the tick the trigger computes.
        val seeded = InMemoryJournal()
        val tick = seeded.seedHourly("retry")
        seeded.backfillSchedule(ScheduleId("retry"), tick, tick)
        postFlash(consoleApp(seeded), "/console/schedules", "action" to "trigger", "scheduleId" to "retry") shouldContain
            "Tick 'schedule:retry:${tick.epochSecond}' for schedule 'retry' has already been triggered."

        postFlash(app, "/console/schedules", "action" to "trigger", "scheduleId" to "ghost") shouldContain
            "No schedule with id 'ghost' — nothing was changed."
    }

    test("backfill refuses invalid windows before any journal call; the valid retry claims every tick") {
        val journal = InMemoryJournal()
        journal.seedHourly()
        val app = consoleApp(journal)
        val from = Instant.parse("2026-12-10T00:00:00Z")
        val to = Instant.parse("2026-12-10T02:00:00Z")

                // Out-of-order window: the evaluator's fail-fast text, before the journal.
        postFlash(
            app, "/console/schedules", "action" to "backfill",
            "scheduleId" to "hourly", "from" to "$to", "to" to "$from",
        ) shouldContain
            "backfill 'from' ($to) must not be after 'to' ($from)"

        // Span over the surfaced BackfillBounds default (31 days).
        postFlash(
            app, "/console/schedules", "action" to "backfill", "scheduleId" to "hourly",
            "from" to "2026-01-10T00:00:00Z", "to" to "2026-12-10T00:00:00Z",
        ) shouldContain "exceeds maxWindow (PT744H)"

        // Unparseable instant: the field named with the expected shape.
        postFlash(
            app, "/console/schedules", "action" to "backfill",
            "scheduleId" to "hourly", "from" to "yesterday", "to" to "$to",
        ) shouldContain
            "invalid from 'yesterday' — expected an ISO-8601 instant"

        // The maxWindow override applies to the route-side check.
        postFlash(
            app, "/console/schedules", "action" to "backfill", "scheduleId" to "hourly",
            "from" to "$from", "to" to "$to", "maxWindow" to "PT1H",
        ) shouldContain "exceeds maxWindow (PT1H)"

        // The journal's own maxTicks arm (3 hourly ticks in the window, bound 2) —
        // its fail-fast before its first insert, rendered as the flash's reason.
        postFlash(
            app, "/console/schedules", "action" to "backfill", "scheduleId" to "hourly",
            "from" to "$from", "to" to "$to", "maxTicks" to "2",
        ) shouldContain "exceeds maxTicks (2)"

        // Zero-side-effects proof: none of the refused posts left a workflow header
        // behind — the first valid window claims ALL 3 hourly ticks (00:00..02:00).
        postFlash(
            app, "/console/schedules", "action" to "backfill",
            "scheduleId" to "hourly", "from" to "$from", "to" to "$to",
        ) shouldContain
            "Backfill of 'hourly' claimed 3 tick(s)"

        // And a retried valid request dedups to an empty claim list.
        postFlash(
            app, "/console/schedules", "action" to "backfill",
            "scheduleId" to "hourly", "from" to "$from", "to" to "$to",
        ) shouldContain
            "claimed 0 new ticks in [$from, $to]"
    }

    test("backfill renders the claimed ticks with their workflow ids and scheduledAt instants") {
        val journal = InMemoryJournal()
        journal.seedHourly()
        val app = consoleApp(journal)
        val from = Instant.parse("2026-12-10T00:00:00Z")
        val to = Instant.parse("2026-12-10T01:00:00Z")

        val html = postFlash(
            app, "/console/schedules", "action" to "backfill",
            "scheduleId" to "hourly", "from" to "$from", "to" to "$to",
        )
        html shouldContain "Backfill of 'hourly' claimed 2 tick(s) in [$from, $to]:"
        html shouldContain "schedule:hourly:${from.epochSecond} @ $from"
        html shouldContain "schedule:hourly:${to.epochSecond} @ $to"
    }

    test("backfill on an unknown schedule renders the not-found flash") {
        val journal = InMemoryJournal()
        journal.seedHourly()
        postFlash(
            consoleApp(journal), "/console/schedules", "action" to "backfill",
            "scheduleId" to "ghost", "from" to "2026-12-10T00:00:00Z", "to" to "2026-12-10T01:00:00Z",
        ) shouldContain "No schedule with id 'ghost' — nothing was changed."
    }

    test("the schedules page is capability-gated: nav hidden, and GET and POST answer the 501 notice") {
        // RunListing without ScheduleJournal — the runs pages serve, schedules does not.
        class ListingOnlyJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
            Journal by delegate, RunListing by delegate

        val app = consoleApp(ListingOnlyJournal())
        val home = app.client.get("/console").bodyAsText()
        home shouldNotContain "href=\"/console/schedules\""

        val page = app.client.get("/console/schedules")
        page.status.value shouldBe 501
        page.bodyAsText() shouldContain "dev.suspendo.core.ScheduleJournal"

        val pause = app.client.post("/console/schedules") {
            setBody(FormDataContent(Parameters.build { append("action", "pause"); append("scheduleId", "hourly") }))
        }
        pause.status.value shouldBe 501
        pause.bodyAsText() shouldContain "dev.suspendo.core.ScheduleJournal"
    }
})
