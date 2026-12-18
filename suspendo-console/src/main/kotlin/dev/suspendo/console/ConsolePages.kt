package dev.suspendo.console

import dev.suspendo.core.Journal
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlin.reflect.KClass
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.div
import kotlinx.html.h1
import kotlinx.html.head
import kotlinx.html.li
import kotlinx.html.main
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.title
import kotlinx.html.ul
import kotlinx.html.unsafe

/**
 * What one request's render sees: the console-wide wiring ([basePath],
 * [journal], [pageSize], the page registry) plus the request's flash message.
 * The later console slices read the journal through the same capability casts
 * the admin routes perform and answer through the [ConsolePage.handle] route.
 */
// LongParameterList: one bundle carrying the console-wide wiring (the mounted
// prefix, the single journal, the page size, the registry) is what every page
// handler reads — the same single-journal shape the plugin configures once.
@Suppress("LongParameterList")
internal class ConsoleContext(
    /** The console's mounted prefix — every page href is built from it. */
    val basePath: String,

    /** The bound journal; pages cast it to their optional capabilities. */
    val journal: Journal,

    /** Listing page size ([ConsoleConfig.pageSize]) for the later slices. */
    val pageSize: Int,

    /** The console's page registry; the navigation renders from it. */
    val pages: List<ConsolePage>,

    /** The one-shot message carried on this request's URL, if any. */
    val flash: String? = null,
) {
    /** The href a console navigation link points at. */
    fun href(page: ConsolePage): String {
        val suffix = if (page.path.isEmpty()) "" else "/${page.path}"
        return "$basePath$suffix"
    }

    /** The same context with the request's flash message attached. */
    fun withFlash(message: String?): ConsoleContext =
        ConsoleContext(basePath, journal, pageSize, pages, message)
}

/**
 * One console page (design notes D25): a navigation entry that declares the
 * journal capability it needs and the route that serves it. A page whose
 * capability the journal lacks is hidden from the navigation; addressed
 * directly it renders the capability-missing notice with HTTP 501 — the
 * admin routes' answer, in the console's HTML shape.
 */
// LongParameterList: the page declaration is the registry's single unit —
// identity, nav title, path, the declared capability, and its route handler.
@Suppress("LongParameterList")
internal class ConsolePage(
    /** Stable page id (the navigation's key; later slices link by it). */
    val id: String,

    /** The human title in the navigation and on the page. */
    val title: String,

    /** Path below [ConsoleContext.basePath]; `""` is the console home. */
    val path: String,

    /**
     * The optional journal capability the page reads — a core capability
     * interface (`RunQuery`, `QueueJournal`, ...); `null` for pages that
     * always render (the home shell, the metrics summary).
     */
    val requiredCapability: KClass<*>?,

    /**
     * The route handler: reads the journal through the page's capability,
     * renders the page inside [consoleLayout], and answers form posts with
     * [respondSeeOther]. Only invoked when the capability is present.
     */
    val handle: suspend ApplicationCall.(ConsoleContext) -> Unit,
) {
    /** Whether the bound journal provides this page's capability. */
    fun availableOn(journal: Journal): Boolean =
        requiredCapability == null || requiredCapability.java.isInstance(journal)
}

/** The console home: the layout shell every slice renders inside. */
private val consoleHome = ConsolePage(
    id = "home",
    title = "Overview",
    path = "",
    requiredCapability = null,
    handle = { context ->
        respondHtml { consoleLayout(context) { h1 { +"Suspendo console" } } }
    },
)

/** The console's page registry — the home shell until the later slices land. */
internal val defaultConsolePages: List<ConsolePage> = listOf(consoleHome)

/**
 * Mounts the console's routes ([ConsoleContext.pages] through the
 * capability gate) on the host application.
 */
internal fun Application.suspendoConsoleRoutes(context: ConsoleContext) {
    routing {
        context.pages.forEach { page -> consolePage(context, page) }
    }
}

/**
 * One page's route behind the capability gate: a journal that provides the
 * capability gets the page's handler; one that does not gets the
 * capability-missing notice with HTTP 501.
 */
private fun Route.consolePage(context: ConsoleContext, page: ConsolePage) {
    get(context.href(page)) {
        val pageContext = context.withFlash(call.flashMessage())
        if (page.availableOn(pageContext.journal)) {
            page.handle(call, pageContext)
        } else {
            call.respondHtml(HttpStatusCode.NotImplemented) {
                consoleLayout(pageContext) { capabilityNotice(page) }
            }
        }
    }
}

// Inline stylesheet — the D25 posture rules out a static-asset pipeline, and
// a layout the operator can scan is worth these few rules.
private const val CONSOLE_CSS = """
body { font-family: system-ui, sans-serif; margin: 0; }
nav { background: #1f2937; padding: 0.5rem 1rem; }
nav ul { display: flex; gap: 1rem; list-style: none; margin: 0; padding: 0; }
nav a { color: #f9fafb; text-decoration: none; }
main { padding: 1rem; }
.flash { background: #ecfdf5; border: 1px solid #10b981; margin: 1rem; padding: 0.5rem 1rem; }
"""

/**
 * The console layout (design notes D25 slice 1): the navigation shell over
 * [ConsoleContext.pages] (capability-missing pages hidden), the flash message
 * banner when the request carries one, and the page body inside `main`.
 * Later slices render their pages through this function only.
 */
internal fun HTML.consoleLayout(context: ConsoleContext, body: FlowContent.() -> Unit) {
    head {
        title { +"Suspendo console" }
        style { unsafe { raw(CONSOLE_CSS) } }
    }
    body {
        nav {
            ul {
                context.pages
                    .filter { it.availableOn(context.journal) }
                    .forEach { page ->
                        li { a(href = context.href(page)) { +page.title } }
                    }
            }
        }
        context.flash?.let { message -> div(classes = "flash") { +message } }
        main { body() }
    }
}

/**
 * The capability-missing notice — the console's 501-equivalent: names the
 * page and the core capability interface the bound journal does not provide.
 */
private fun FlowContent.capabilityNotice(page: ConsolePage) {
    val capability = page.requiredCapability?.qualifiedName
    h1 { +page.title }
    p {
        +"This page needs a journal implementing $capability — the bound journal does not provide it."
    }
}
