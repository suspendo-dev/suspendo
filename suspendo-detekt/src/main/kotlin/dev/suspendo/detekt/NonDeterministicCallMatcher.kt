package dev.suspendo.detekt

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression

internal enum class CallCategory(val guidance: String) {
    TIME(
        "can cause control-flow divergence on crash replay (D14). " +
            "Move inside step { } or use the durable APIs (WorkflowContext.clock).",
    ),
    DELAY(
        "does not survive crashes and can diverge on replay (D14). " +
            "Move inside step { } or use the durable APIs (WorkflowContext.delayUntil).",
    ),
    RANDOM(
        "produces different values on crash replay (D14). " +
            "Move inside step { } or use the durable APIs.",
    ),
    FILE_IO(
        "can return different results or repeat side effects on crash replay (D14). " +
            "Move inside step { } or use the durable APIs.",
    ),
    NETWORK_IO(
        "can return different results or repeat side effects on crash replay (D14). " +
            "Move inside step { } or use the durable APIs.",
    ),
}

internal data class CallMatch(
    val callId: String,
    val category: CallCategory,
    val reportElement: KtElement,
) {
    fun formatMessage(): String =
        "Non-deterministic call '$callId' inside workflow body outside step { } ${category.guidance}"
}

internal data class CallInfo(
    val calleeName: String,
    val receiverExpression: KtExpression?,
    val receiverText: String?,
    val argCount: Int,
    val reportElement: KtElement,
) {
    companion object {
        private val WHITESPACE = Regex("\\s+")

        /** Single extraction path for callee/receiver info shared by every matcher. */
        fun from(expression: KtCallExpression): CallInfo? {
            val callee = (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
            val qualifiedParent = (expression.parent as? KtQualifiedExpression)
                ?.takeIf { it.selectorExpression === expression }
            val receiver = qualifiedParent?.receiverExpression
            return CallInfo(
                calleeName = callee,
                receiverExpression = receiver,
                receiverText = receiver?.text?.replace(WHITESPACE, ""),
                argCount = expression.valueArguments.size,
                reportElement = qualifiedParent ?: expression,
            )
        }
    }

    fun matchesReceiverType(simpleName: String, pkg: String, imports: FileImports): Boolean {
        val text = receiverText ?: return false
        return text == "$pkg.$simpleName" ||
            (text == simpleName && imports.isNotConflictingImport(simpleName, setOf(pkg))) ||
            imports.resolvedFqn(text) == "$pkg.$simpleName"
    }

    fun matchesUnqualifiedCall(fqn: String, simpleName: String, imports: FileImports): Boolean {
        if (receiverText != null) return false
        val resolved = imports.resolvedFqn(calleeName)
        return resolved == fqn || (calleeName == simpleName && resolved == null)
    }

    fun matchesTypeConstructor(simpleName: String, pkg: String, imports: FileImports): Boolean {
        val fqn = "$pkg.$simpleName"
        return matchesUnqualifiedCall(fqn, simpleName, imports) ||
            (receiverText == pkg && calleeName == simpleName)
    }

    fun matchesStaticImport(ownerFqn: String, methodName: String, imports: FileImports): Boolean =
        receiverText == null &&
            (
                imports.resolvedFqn(calleeName) == "$ownerFqn.$methodName" ||
                    (calleeName == methodName && imports.isImportedFrom(methodName, ownerFqn))
                )
}

internal object NonDeterministicCallMatcher {

    private val matchers: List<(CallInfo, FileImports) -> CallMatch?> = listOf(
        TimeMatcher::matchSystemClock,
        TimeMatcher::matchJavaTime,
        TimeMatcher::matchDate,
        TimeMatcher::matchDelay,
        RandomMatcher::matchRandom,
        RandomMatcher::matchUuid,
        IoAndNetworkMatcher::matchNetworkIo,
        IoAndNetworkMatcher::matchFileIo,
    )

    fun match(expression: KtCallExpression, imports: FileImports): CallMatch? =
        CallInfo.from(expression)?.let { info -> matchers.firstNotNullOfOrNull { it(info, imports) } }
}
