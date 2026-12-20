package dev.suspendo.spring.boot

import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.QueueItemStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Duration
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.servlet.function.ServerRequest

/** The converters the functional-MVC [ServerRequest] factory needs. */
private val converters: MutableList<HttpMessageConverter<*>> = mutableListOf(MappingJackson2HttpMessageConverter())

/** Builds the [ServerRequest] the routes hand the parsers, params included. */
private fun request(path: String, vararg params: Pair<String, String>): ServerRequest {
    val servletRequest = MockHttpServletRequest("GET", path)
    params.forEach { (name, value) -> servletRequest.addParameter(name, value) }
    return ServerRequest.create(servletRequest, converters)
}

/**
 * The admin endpoints' parameter parsers (issue #293) pinned one branch at a
 * time: the absent / blank / boundary / malformed inputs of the item listing
 * query, the retention cutoff, the prune batch size, and the queue item path
 * id — each with the Ktor route's exact operator-facing message text.
 */
class SuspendoAdminParamsSpec : FunSpec({

    test("parseQueueItemQuery: an absent or blank status means all statuses (null filter)") {
        parseQueueItemQuery(request("/admin/queues/emails/items")).getOrThrow().status shouldBe null
        parseQueueItemQuery(request("/admin/queues/emails/items", "status" to "")).getOrThrow().status shouldBe null
        parseQueueItemQuery(request("/admin/queues/emails/items", "status" to "  ")).getOrThrow().status shouldBe null
    }

    test("parseQueueItemQuery: a known status parses; an unknown one fails with the Ktor text") {
        parseQueueItemQuery(request("/admin/queues/emails/items", "status" to "RUNNING"))
            .getOrThrow().status shouldBe QueueItemStatus.RUNNING
        parseQueueItemQuery(request("/admin/queues/emails/items", "status" to "WEIRD"))
            .exceptionOrNull()?.message shouldBe
            "invalid status 'WEIRD' — expected one of PENDING, RUNNING, COMPLETED, FAILED, DEAD"
    }

    test("parseQueueItemQuery: limit defaults to 50 when absent or blank, verbatim when positive") {
        parseQueueItemQuery(request("/admin/queues/emails/items")).getOrThrow().limit shouldBe QUEUE_ITEMS_DEFAULT_LIMIT
        parseQueueItemQuery(request("/admin/queues/emails/items", "limit" to "")).getOrThrow().limit shouldBe
            QUEUE_ITEMS_DEFAULT_LIMIT
        parseQueueItemQuery(request("/admin/queues/emails/items", "limit" to "1")).getOrThrow().limit shouldBe 1
        parseQueueItemQuery(request("/admin/queues/emails/items", "limit" to "499")).getOrThrow().limit shouldBe 499
    }

    test("parseQueueItemQuery: limit caps at 500") {
        parseQueueItemQuery(request("/admin/queues/emails/items", "limit" to "500")).getOrThrow().limit shouldBe
            QUEUE_ITEMS_MAX_LIMIT
        parseQueueItemQuery(request("/admin/queues/emails/items", "limit" to "501")).getOrThrow().limit shouldBe
            QUEUE_ITEMS_MAX_LIMIT
    }

    test("parseQueueItemQuery: zero, negative, or non-numeric limit fails with the Ktor text") {
        listOf("0", "-3", "zero").forEach { raw ->
            parseQueueItemQuery(request("/admin/queues/emails/items", "limit" to raw))
                .exceptionOrNull()?.message shouldBe "invalid limit '$raw' — expected a positive integer"
        }
    }

    test("parseRetention: a missing or blank parameter fails with the missing text") {
        parseRetention(null).exceptionOrNull()?.message shouldBe
            "missing required query parameter 'retention' — an ISO-8601 duration, e.g. retention=PT168H"
        parseRetention("").exceptionOrNull()?.message shouldBe
            "missing required query parameter 'retention' — an ISO-8601 duration, e.g. retention=PT168H"
        parseRetention("   ").exceptionOrNull()?.message shouldBe
            "missing required query parameter 'retention' — an ISO-8601 duration, e.g. retention=PT168H"
    }

    test("parseRetention: an ISO-8601 duration parses; zero is accepted; negative is refused") {
        parseRetention("PT168H").getOrThrow() shouldBe Duration.ofHours(168)
        parseRetention("PT0S").getOrThrow() shouldBe Duration.ZERO
        parseRetention("PT-1H").exceptionOrNull()?.message shouldBe "invalid retention 'PT-1H' — must not be negative"
    }

    test("parseRetention: an unparsable value fails naming the value and the expected shape") {
        parseRetention("seven days").exceptionOrNull()?.message shouldContain "invalid retention 'seven days'"
        parseRetention("seven days").exceptionOrNull()?.message shouldContain "expected an ISO-8601 duration"
    }

    test("parseBatchSize: absent or blank means the default; a positive value is capped at 1000") {
        parseBatchSize(null).getOrThrow() shouldBe DEFAULT_PRUNE_BATCH_SIZE
        parseBatchSize("").getOrThrow() shouldBe DEFAULT_PRUNE_BATCH_SIZE
        parseBatchSize("  ").getOrThrow() shouldBe DEFAULT_PRUNE_BATCH_SIZE
        parseBatchSize("1").getOrThrow() shouldBe 1
        parseBatchSize("1000").getOrThrow() shouldBe RETENTION_PRUNE_MAX_BATCH_SIZE
        parseBatchSize("1001").getOrThrow() shouldBe RETENTION_PRUNE_MAX_BATCH_SIZE
    }

    test("parseBatchSize: zero, negative, or non-numeric values fail with the Ktor text") {
        listOf("0", "-1", "many").forEach { raw ->
            parseBatchSize(raw).exceptionOrNull()?.message shouldBe
                "invalid batchSize '$raw' — expected a positive integer"
        }
    }

    test("parseQueueItemId: a positive id parses; anything else fails with the Ktor text") {
        parseQueueItemId("42").getOrThrow() shouldBe 42L
        listOf("abc", "0", "-5").forEach { raw ->
            parseQueueItemId(raw).exceptionOrNull()?.message shouldBe
                "invalid queue item id '$raw' — expected a positive integer"
        }
    }

    test("QUEUE_ITEM_STATUS_NAMES renders the enum order verbatim — the 400 text's tail") {
        QUEUE_ITEM_STATUS_NAMES shouldBe "PENDING, RUNNING, COMPLETED, FAILED, DEAD"
    }
})
