package dev.suspendo.ktor

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import dev.suspendo.core.Suspendo as CoreSuspendo

class SuspendoScheduleDeleteBackfillRoutesSpec : FunSpec({

    test("admin schedule delete route removes the schedule from ACTIVE and PAUSED, 404 unknown, 501 unsupported") {
        val journal = InMemoryJournal()
        val spec = ScheduleSpec(ScheduleId("doomed"), ScheduleTrigger.Cron("0 4 * * *"))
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
            // Delete from ACTIVE: 202 with the action echo...
            val delResp = app.client.post("/admin/schedules/doomed/delete")
            delResp.status.value shouldBe 202
            val delJson = Json.parseToJsonElement(delResp.bodyAsText()).jsonObject
            delJson["scheduleId"]?.jsonPrimitive?.content shouldBe "doomed"
            delJson["action"]?.jsonPrimitive?.content shouldBe "delete"
            delJson["status"]?.jsonPrimitive?.content shouldBe "deleted"
            // ...and the schedule is gone from the listing.
            val listAfter = app.client.get("/admin/schedules")
            listAfter.status.value shouldBe 200
            Json.parseToJsonElement(listAfter.bodyAsText()).jsonArray.size shouldBe 0
            // Deleting (or any write on) the now-unknown id answers 404.
            app.client.post("/admin/schedules/doomed/delete").status.value shouldBe 404
            app.client.post("/admin/schedules/never-existed/delete").status.value shouldBe 404

            // Delete is legal from PAUSED too — no conflict arm.
            runBlocking { CoreSuspendo.applySchedules(journal, listOf(spec)) }
            app.client.post("/admin/schedules/doomed/pause").status.value shouldBe 202
            app.client.post("/admin/schedules/doomed/delete").status.value shouldBe 202
            val listFinal = app.client.get("/admin/schedules")
            Json.parseToJsonElement(listFinal.bodyAsText()).jsonArray.size shouldBe 0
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
            val del501 = noSchedulesApp.client.post("/admin/schedules/doomed/delete")
            del501.status.value shouldBe 501
            del501.bodyAsText() shouldContain "ScheduleJournal"
        } finally {
            runBlocking { noSchedulesApp.stop() }
        }
    }

    test("admin schedule backfill route lists claimed ticks, refuses bad windows with zero side effects") {
        val journal = InMemoryJournal()
        val spec = ScheduleSpec(ScheduleId("hourly"), ScheduleTrigger.Cron("0 * * * *"))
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
            // Oversized window (> BackfillBounds.DEFAULT's 31 days): 400 BEFORE the journal
            // is consulted (the real-backend zero-side-effects case the issue pins — the
            // proof lands further down: the subsequent valid request claims every tick).
            val spanFrom = Instant.parse("2026-01-01T00:00:00Z")
            val spanTo = Instant.parse("2026-12-01T00:00:00Z")
            val spanResp = app.client.post("/admin/schedules/hourly/backfill?from=$spanFrom&to=$spanTo")
            spanResp.status.value shouldBe 400
            spanResp.bodyAsText() shouldContain "exceeds maxWindow"

            // maxTicks violation (3 hourly ticks in the window, bound 2): the journal's
            // own fail-fast before its first insert — still 400.
            val winFrom = Instant.parse("2026-12-10T00:00:00Z")
            val winTo = Instant.parse("2026-12-10T02:00:00Z")
            val ticksResp = app.client.post("/admin/schedules/hourly/backfill?from=$winFrom&to=$winTo&maxTicks=2")
            ticksResp.status.value shouldBe 400
            ticksResp.bodyAsText() shouldContain "exceeds maxTicks"

            // Zero-side-effects proof: neither refused request left a workflow header
            // behind — the first valid window claims ALL 3 hourly ticks (00:00, 01:00,
            // 02:00), which a leaked header would have deduplicated away.
            val okResp = app.client.post("/admin/schedules/hourly/backfill?from=$winFrom&to=$winTo")
            okResp.status.value shouldBe 200
            val ticks = Json.parseToJsonElement(okResp.bodyAsText()).jsonArray
            ticks.size shouldBe 3
            val first = ticks.first().jsonObject
            first["scheduleId"]?.jsonPrimitive?.content shouldBe "hourly"
            first["scheduledAt"]?.jsonPrimitive?.content shouldBe winFrom.toString()
            first["workflowId"]?.jsonPrimitive?.content shouldBe "schedule:hourly:${winFrom.epochSecond}"

            // A retried request dedups to an empty claim list (insert-if-absent — no
            // second claim of any tick).
            val retryResp = app.client.post("/admin/schedules/hourly/backfill?from=$winFrom&to=$winTo")
            retryResp.status.value shouldBe 200
            Json.parseToJsonElement(retryResp.bodyAsText()).jsonArray.size shouldBe 0

            // Inverted window, unparsable/missing instants, invalid overrides: 400 each.
            app.client.post("/admin/schedules/hourly/backfill?from=$winTo&to=$winFrom").status.value shouldBe 400
            app.client.post("/admin/schedules/hourly/backfill?from=not-an-instant&to=$winTo").status.value shouldBe 400
            app.client.post("/admin/schedules/hourly/backfill?to=$winTo").status.value shouldBe 400
            app.client.post("/admin/schedules/hourly/backfill?from=$winFrom&to=$winTo&maxWindow=PT0S").status.value shouldBe 400
            app.client.post("/admin/schedules/hourly/backfill?from=$winFrom&to=$winTo&maxTicks=0").status.value shouldBe 400

            // Unknown schedule: 404.
            app.client.post("/admin/schedules/missing/backfill?from=$winFrom&to=$winTo").status.value shouldBe 404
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
            val backfill501 = noSchedulesApp.client.post(
                "/admin/schedules/hourly/backfill?from=2026-12-10T00:00:00Z&to=2026-12-10T02:00:00Z",
            )
            backfill501.status.value shouldBe 501
            backfill501.bodyAsText() shouldContain "ScheduleJournal"
        } finally {
            runBlocking { noSchedulesApp.stop() }
        }
    }
})
