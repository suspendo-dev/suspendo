package dev.suspendo.detekt

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import io.gitlab.arturbosch.detekt.api.config
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList

/**
 * Flags stdout writes inside a `workflow { ... }` lambda outside any nested
 * `step { ... }` block (design notes, M20 Tier-2).
 *
 * Suspendo replays a workflow function from the top after a crash, skipping
 * completed `step { ... }` blocks by returning their journaled payloads (D2).
 * A stdout write executed outside `step { ... }` prints again on every replay,
 * duplicating operator-facing output, while the identical call inside
 * `step { ... }` runs once per commit and is legitimate.
 *
 * Escape hatches: move the write into `step("name") { ... }`, log outside the
 * workflow, annotate with `@Suppress("PrintlnInWorkflow")`, allowlist specific
 * calls via the `ignoredCalls` configuration option, or set
 * `flagsSystemStreams = false` to keep `System.out` / `System.err` legal.
 */
public class PrintlnInWorkflow(
    config: Config = Config.empty,
) : Rule(config) {

    override val issue: Issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "stdout writes inside a Suspendo workflow body outside step { } duplicate on every " +
            "crash replay and mislead operators (design notes, M20).",
        debt = Debt.TEN_MINS,
    )

    override val active: Boolean
        get() = valueOrDefault("active", true)

    private val ignoredCalls: Set<String> by config(emptyList<String>()) { it.toSet() }

    /** When `false`, `System.out` / `System.err` findings are silenced; bare `println` stays flagged. */
    private val flagsSystemStreams: Boolean by config(true)

    private var fileImports: FileImports = FileImports.EMPTY
    private var hasLocalPrintRedefinition: Boolean = false
    private val scopeStack: ArrayDeque<ScopeKind> = ArrayDeque()

    override fun visitKtFile(file: KtFile) {
        fileImports = FileImports.from(file)
        hasLocalPrintRedefinition = file.declarations.any { declaration ->
            declaration is KtNamedFunction && declaration.name in PRINT_FUNCTION_NAMES
        }
        scopeStack.clear()
        try {
            super.visitKtFile(file)
        } finally {
            scopeStack.clear()
            fileImports = FileImports.EMPTY
            hasLocalPrintRedefinition = false
        }
    }

    override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
        val enteredScope = scopeKindFor(lambdaExpression)
        if (enteredScope != null) {
            scopeStack.addLast(enteredScope)
        }
        try {
            super.visitLambdaExpression(lambdaExpression)
        } finally {
            if (enteredScope != null) {
                scopeStack.removeLast()
            }
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        if (scopeStack.lastOrNull() == ScopeKind.WORKFLOW) {
            val match = PrintlnMatcher.match(expression, fileImports, hasLocalPrintRedefinition)
            if (match != null && isReportable(match)) {
                report(CodeSmell(issue, Entity.from(match.reportElement), match.formatMessage()))
            }
        }
        super.visitCallExpression(expression)
    }

    private fun isReportable(match: PrintlnMatch): Boolean =
        !isIgnored(match.callId) &&
            (flagsSystemStreams || !match.callId.startsWith(SYSTEM_STREAM_CALL_PREFIX))

    private fun isIgnored(callId: String): Boolean =
        ignoredCalls.any { ignored -> callId == ignored || callId.endsWith(".$ignored") }

    private fun scopeKindFor(lambdaExpression: KtLambdaExpression): ScopeKind? =
        when (enclosingCallName(lambdaExpression)) {
            WORKFLOW_FUNCTION_NAME -> ScopeKind.WORKFLOW
            STEP_FUNCTION_NAME -> ScopeKind.STEP
            else -> null
        }

    private fun enclosingCallName(lambdaExpression: KtLambdaExpression): String? {
        var node = lambdaExpression.parent
        while (node is KtLabeledExpression || node is KtParenthesizedExpression) {
            node = node.parent
        }
        val callExpression = when (node) {
            is KtLambdaArgument -> node.parent as? KtCallExpression
            is KtValueArgument -> (node.parent as? KtValueArgumentList)?.parent as? KtCallExpression
            else -> null
        }
        return (callExpression?.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
    }

    private enum class ScopeKind {
        WORKFLOW,
        STEP,
    }

    private companion object {
        private const val WORKFLOW_FUNCTION_NAME = "workflow"
        private const val STEP_FUNCTION_NAME = "step"
        private const val SYSTEM_STREAM_CALL_PREFIX = "java.lang.System."

        /** `String?` so `KtNamedFunction.name` (nullable) can be tested with `in`. */
        private val PRINT_FUNCTION_NAMES: Set<String?> = setOf("println", "print")
    }
}
