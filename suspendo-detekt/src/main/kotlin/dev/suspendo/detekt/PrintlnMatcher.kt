package dev.suspendo.detekt

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement

/**
 * A stdout write matched by [PrintlnMatcher]: the flagged call's identifier
 * (used for `ignoredCalls` matching and messages) plus the element to report.
 */
internal data class PrintlnMatch(
    val callId: String,
    val reportElement: KtElement,
) {
    fun formatMessage(): String =
        "stdout write '$callId' inside workflow body outside step { } duplicates on every crash replay. " +
            "Move into step { } or log outside the workflow."
}

/**
 * Matches stdout writes that duplicate on crash replay when executed inside a
 * `workflow { ... }` body outside `step { ... }` (design notes, M20 Tier-2):
 *
 * - unqualified `println(...)` / `print(...)` — explicitly or alias-imported
 *   from `kotlin.io`, `kotlin.io`-qualified FQN calls, or the
 *   unmatched-simple-name heuristic, guarded against files that redefine the
 *   names locally or import a conflicting `println` / `print`;
 * - `System.out.print*` / `println` / `format` / `printf`;
 * - any `System.err.*` call.
 *
 * Distinct from [IoAndNetworkMatcher]: its method sets contain no
 * `println` / `print` / `System.out` / `System.err` and its file-IO matchers
 * require File/Path receivers, so the two rules never overlap.
 */
internal object PrintlnMatcher {

    private const val KOTLIN_IO_PACKAGE = "kotlin.io"
    private const val SYSTEM_OUT_CALL_PREFIX = "java.lang.System.out"
    private const val SYSTEM_ERR_CALL_PREFIX = "java.lang.System.err"

    private val PRINT_SIMPLE_NAMES = setOf("println", "print")
    private val SYSTEM_OUT_METHODS = setOf("print", "println", "printf", "format")
    private val SYSTEM_STREAM_RECEIVERS = setOf(
        "System.out",
        "System.err",
        "java.lang.System.out",
        "java.lang.System.err",
    )

    fun match(
        expression: KtCallExpression,
        imports: FileImports,
        hasLocalPrintRedefinition: Boolean,
    ): PrintlnMatch? {
        val info = CallInfo.from(expression) ?: return null
        return matchKotlinIoPrint(info, imports, hasLocalPrintRedefinition) ?: matchSystemStream(info)
    }

    private fun matchKotlinIoPrint(
        info: CallInfo,
        imports: FileImports,
        hasLocalPrintRedefinition: Boolean,
    ): PrintlnMatch? {
        val printName = resolvedPrintName(info, imports) ?: return null
        // A file-local `fun println` shadows the kotlin.io name for bare calls;
        // FQN-qualified and aliased calls still point at kotlin.io explicitly.
        val isBareCallShadowedLocally = hasLocalPrintRedefinition &&
            info.receiverText == null &&
            info.calleeName in PRINT_SIMPLE_NAMES
        return when {
            isBareCallShadowedLocally -> null
            !info.matchesTypeConstructor(printName, KOTLIN_IO_PACKAGE, imports) -> null
            else -> PrintlnMatch("$KOTLIN_IO_PACKAGE.$printName", info.reportElement)
        }
    }

    private fun resolvedPrintName(info: CallInfo, imports: FileImports): String? =
        when {
            info.calleeName in PRINT_SIMPLE_NAMES -> info.calleeName
            else -> PRINT_SIMPLE_NAMES.firstOrNull { name ->
                imports.resolvedFqn(info.calleeName) == "$KOTLIN_IO_PACKAGE.$name"
            }
        }

    private fun matchSystemStream(info: CallInfo): PrintlnMatch? =
        when {
            info.receiverText == null || info.receiverText !in SYSTEM_STREAM_RECEIVERS -> null
            info.receiverText.endsWith(".err") ->
                PrintlnMatch("$SYSTEM_ERR_CALL_PREFIX.${info.calleeName}", info.reportElement)
            info.calleeName !in SYSTEM_OUT_METHODS -> null
            else -> PrintlnMatch("$SYSTEM_OUT_CALL_PREFIX.${info.calleeName}", info.reportElement)
        }
}
