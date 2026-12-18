package dev.suspendo.detekt

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression

/** Guidance shown for the blocking calls [BlockingCallInWorkflow] flags (M20 Tier 2). */
internal enum class BlockingCategory(val guidance: String) {
    RUN_BLOCKING(
        "blocks the workflow worker thread and can deadlock on crash replay. " +
            "Use launch/async or move the work into step { }.",
    ),
    THREAD_BLOCKING(
        "blocks a workflow worker thread and re-executes on crash replay. " +
            "Move the work into step { }.",
    ),
}

internal data class BlockingMatch(
    val callId: String,
    val category: BlockingCategory,
    val reportElement: KtElement,
) {
    fun formatMessage(): String =
        "Blocking call '$callId' inside workflow body outside step { } ${category.guidance}"
}

/**
 * Syntactic matcher for the blocking calls of `BlockingCallInWorkflow`
 * (same `CallInfo`/`FileImports` resolution as `NonDeterministicCallMatcher`).
 *
 * Thread receivers cannot be resolved without the compiler, so `join` is
 * matched on Thread-typed receiver text (`Thread`, FQN, import alias,
 * `Thread.currentThread()`) or a receiver whose last name segment mentions a
 * thread (`threadObj.join()`); suspend `Job.join()` is deliberately not
 * flagged. `wait` is matched on any receiver with 0-2 arguments — the
 * `Object.wait()` overload shapes — the same heuristic posture the
 * `RandomMatcher` receiver checks use.
 */
internal object BlockingMatcher {

    private val TIME_UNIT_CONSTANTS =
        setOf("NANOSECONDS", "MICROSECONDS", "MILLISECONDS", "SECONDS", "MINUTES", "HOURS", "DAYS")

    private val WHITESPACE = Regex("\\s+")

    fun match(expression: KtCallExpression, imports: FileImports): BlockingMatch? {
        val callee = (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        val qualifiedParent = (expression.parent as? KtQualifiedExpression)
            ?.takeIf { it.selectorExpression === expression }
        val receiver = qualifiedParent?.receiverExpression
        val info = CallInfo(
            calleeName = callee,
            receiverExpression = receiver,
            receiverText = receiver?.text?.replace(WHITESPACE, ""),
            argCount = expression.valueArguments.size,
            reportElement = qualifiedParent ?: expression,
        )
        return matchRunBlocking(info, imports)
            ?: matchThreadSleep(info, imports)
            ?: matchTimeUnitSleep(info, imports)
            ?: matchThreadJoin(info, imports)
            ?: matchObjectWait(info)
    }

    fun matchRunBlocking(info: CallInfo, imports: FileImports): BlockingMatch? {
        val isUnqualified = info.matchesUnqualifiedCall("kotlinx.coroutines.runBlocking", "runBlocking", imports)
        val isQualified = info.receiverText == "kotlinx.coroutines" && info.calleeName == "runBlocking"
        return if (isUnqualified || isQualified) {
            BlockingMatch("kotlinx.coroutines.runBlocking", BlockingCategory.RUN_BLOCKING, info.reportElement)
        } else {
            null
        }
    }

    private fun matchThreadSleep(info: CallInfo, imports: FileImports): BlockingMatch? {
        val isDirect = info.calleeName == "sleep" && isThreadReceiver(info.receiverText, imports)
        // matchesStaticImport resolves the call name through the imports, so an
        // aliased `import java.lang.Thread.sleep as pause` is checked by FQN.
        val isStaticImport = info.matchesStaticImport("java.lang.Thread", "sleep", imports)
        return if (isDirect || isStaticImport) {
            BlockingMatch("java.lang.Thread.sleep", BlockingCategory.THREAD_BLOCKING, info.reportElement)
        } else {
            null
        }
    }

    private fun matchTimeUnitSleep(info: CallInfo, imports: FileImports): BlockingMatch? {
        val receiverText = info.receiverText ?: return null
        if (info.calleeName != "sleep") return null
        val unit = receiverText.substringAfterLast('.')
        val typeText = receiverText.substringBeforeLast('.')
        val matched = unit in TIME_UNIT_CONSTANTS && resolvesToTimeUnit(typeText, imports)
        return if (matched) {
            BlockingMatch("java.util.concurrent.TimeUnit.sleep", BlockingCategory.THREAD_BLOCKING, info.reportElement)
        } else {
            null
        }
    }

    private fun matchThreadJoin(info: CallInfo, imports: FileImports): BlockingMatch? {
        if (info.calleeName != "join" || info.argCount > 2) return null
        val receiverText = info.receiverText ?: return null
        val matched = isThreadReceiver(receiverText, imports) || isThreadLikeName(receiverText)
        return if (matched) {
            BlockingMatch("java.lang.Thread.join", BlockingCategory.THREAD_BLOCKING, info.reportElement)
        } else {
            null
        }
    }

    private fun matchObjectWait(info: CallInfo): BlockingMatch? {
        val matched = info.calleeName == "wait" && info.argCount <= 2
        return if (matched) {
            BlockingMatch("java.lang.Object.wait", BlockingCategory.THREAD_BLOCKING, info.reportElement)
        } else {
            null
        }
    }

    /** `Thread`-typed receiver text, including a `Thread.currentThread()` chain head. */
    private fun isThreadReceiver(receiverText: String?, imports: FileImports): Boolean {
        if (receiverText == null) return false
        val base = receiverText.substringBeforeLast(".currentThread()")
        return resolvesToThread(base, imports)
    }

    private fun resolvesToThread(text: String, imports: FileImports): Boolean =
        text == "java.lang.Thread" ||
            (text == "Thread" && imports.isNotConflictingImport("Thread", setOf("java.lang"))) ||
            imports.resolvedFqn(text) == "java.lang.Thread"

    private fun resolvesToTimeUnit(text: String, imports: FileImports): Boolean =
        text == "java.util.concurrent.TimeUnit" ||
            (
                text == "TimeUnit" &&
                    imports.isNotConflictingImport("TimeUnit", setOf("java.util.concurrent"))
                ) ||
            imports.resolvedFqn(text) == "java.util.concurrent.TimeUnit"

    private fun isThreadLikeName(receiverText: String): Boolean =
        receiverText.substringAfterLast('.').contains("thread", ignoreCase = true)
}
