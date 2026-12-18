package dev.suspendo.detekt

import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.RuleSet
import io.gitlab.arturbosch.detekt.api.RuleSetProvider

/**
 * Detekt [RuleSetProvider] for Suspendo workflows (design notes, D14).
 *
 * Loaded automatically via `META-INF/services/io.gitlab.arturbosch.detekt.api.RuleSetProvider`
 * when consumers add `detektPlugins("io.github.suspendo-dev:suspendo-detekt:<version>")`.
 * Exposes the `suspendo` rule set containing [NonDeterministicCallInWorkflow],
 * [BlockingCallInWorkflow], and [PrintlnInWorkflow].
 */
public class SuspendoRuleSetProvider : RuleSetProvider {

    override val ruleSetId: String = RULE_SET_ID

    override fun instance(config: Config): RuleSet =
        RuleSet(
            id = ruleSetId,
            rules = listOf(
                NonDeterministicCallInWorkflow(config),
                BlockingCallInWorkflow(config),
                PrintlnInWorkflow(config),
            ),
        )

    public companion object {
        /** Identifier of the Suspendo detekt rule set in `detekt.yml`. */
        public const val RULE_SET_ID: String = "suspendo"
    }
}
