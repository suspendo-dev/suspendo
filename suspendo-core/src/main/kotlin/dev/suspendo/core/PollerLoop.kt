package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import kotlin.time.toKotlinDuration

/**
 * Shared scan-loop runner behind the four pollers' `start` functions (issue #174):
 * one immediate scan, then a scan every [scanInterval]. A non-cancellation failure
 * of a scan is delivered to the scope's [CoroutineExceptionHandler] and the loop
 * keeps scanning — one failed scan (a database blip, a failing queue item) never
 * stops the poller. In a scope without a handler the exception escapes and fails
 * the job exactly as before. [CancellationException] always propagates: cancel the
 * returned [Job] to stop the poller.
 */
// TooGenericExceptionCaught: the loop's isolation rule must classify any scan
// failure — cancellation is separated from the handler delivery below.
@Suppress("TooGenericExceptionCaught")
internal fun CoroutineScope.launchScanLoop(scanInterval: Duration, scan: suspend () -> Unit): Job = launch {
    while (isActive) {
        try {
            scan()
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            val handler = coroutineContext[CoroutineExceptionHandler]
            if (handler == null) throw cause
            handler.handleException(coroutineContext, cause)
        }
        delay(scanInterval.toKotlinDuration())
    }
}
