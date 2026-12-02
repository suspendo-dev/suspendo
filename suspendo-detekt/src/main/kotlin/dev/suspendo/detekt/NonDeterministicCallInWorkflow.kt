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
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList

/**
 * Flags common non-deterministic calls inside a `workflow { ... }` lambda
 * outside any nested `step { ... }` block (design notes, D14 Tier-1).
 *
 * Suspendo replays a workflow function from the top after a crash, skipping
 * completed `step { ... }` blocks by returning their journaled payloads (D2).
 * Calls to wall-clock time, randomness, real-time coroutine `delay`, or direct
 * file/network I/O executed outside `step { ... }` can return different values
 * on replay and silently diverge workflow control flow.
 *
 * Escape hatches: wrap the work in `step("name") { ... }`, use Suspendo's
 * durable APIs (`WorkflowContext.clock`, `WorkflowContext.delayUntil`),
 * annotate with `@Suppress("NonDeterministicCallInWorkflow")`, or allowlist
 * specific calls via the `ignoredCalls` configuration option.
 */
public class NonDeterministicCallInWorkflow(
    config: Config = Config.empty,
) : Rule(config) {

    override val issue: Issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "Non-deterministic calls inside a Suspendo workflow body outside step { } " +
            "can diverge across crash replays (design notes, D14).",
        debt = Debt.TEN_MINS,
    )

    override val active: Boolean
        get() = valueOrDefault("active", true)

    private val ignoredCalls: Set<String> by config(emptyList<String>()) { it.toSet() }

    private var fileImports: FileImports = FileImports.EMPTY
    private val scopeStack: ArrayDeque<ScopeKind> = ArrayDeque()

    override fun visitKtFile(file: KtFile) {
        fileImports = FileImports.from(file)
        scopeStack.clear()
        try {
            super.visitKtFile(file)
        } finally {
            scopeStack.clear()
            fileImports = FileImports.EMPTY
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
            val match = NonDeterministicCallMatcher.match(expression, fileImports)
            if (match != null && !isIgnored(match.callId)) {
                report(CodeSmell(issue, Entity.from(match.reportElement), match.formatMessage()))
            }
        }
        super.visitCallExpression(expression)
    }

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
    }
}
