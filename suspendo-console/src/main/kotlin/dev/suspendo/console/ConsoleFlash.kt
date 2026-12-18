package dev.suspendo.console

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * The query parameter carrying the console's flash message (design notes D25
 * slice 1): the one-shot operator message a form post leaves behind. It lives
 * on the redirect target's URL — no session state, the 0.x posture — and is
 * rendered once by the layout, because links the page renders never carry it.
 */
internal const val FLASH_PARAM = "flash"

/**
 * The flash message carried on this request's URL — what a preceding form
 * post's 303 redirect left here — or `null`.
 */
internal fun ApplicationCall.flashMessage(): String? = request.queryParameters[FLASH_PARAM]

/**
 * The console's form-post answer, shared by every later slice's forms
 * (design notes D25): post/redirect/get — a `303 See Other` pointing at
 * [location], with [flash] attached as the target's one-shot message
 * (`?flash=...`). The redirect makes a browser reload re-GET instead of
 * re-POSTing the journal mutation; the flash renders the action's outcome
 * (the typed refusals included) exactly once.
 */
internal suspend fun ApplicationCall.respondSeeOther(location: String, flash: String? = null) {
    val encoded = flash
        ?.let { URLEncoder.encode(it, StandardCharsets.UTF_8) }
        ?.replace("+", "%20")
    val separator = if (location.contains('?')) "&" else "?"
    val target = if (encoded == null) location else "$location$separator$FLASH_PARAM=$encoded"
    response.headers.append(HttpHeaders.Location, target)
    respond(HttpStatusCode.SeeOther)
}
