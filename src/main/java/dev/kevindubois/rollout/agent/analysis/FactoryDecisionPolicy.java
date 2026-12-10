package dev.kevindubois.rollout.agent.analysis;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;

/**
 * Deterministic Java policy that combines the System One atomic probabilities
 * ({@code conclusion_contradicted}, {@code evidence_sufficient},
 * {@code failure_mode}) with retry-budget state to route each measurement to
 * {@link FactoryAction#PROMOTE}, {@link FactoryAction#GATHER_MORE_EVIDENCE},
 * {@link FactoryAction#REPAIR}, or {@link FactoryAction#STOP}.
 */
@ApplicationScoped
public class FactoryDecisionPolicy {

    private final int defaultRepairBudget;
    private final double contradictedThreshold;
    private final double sufficientThreshold;
    private final double failureModeThreshold;

    @Inject
    public FactoryDecisionPolicy(
            @ConfigProperty(name = "factory.repair.budget", defaultValue = "3") int defaultRepairBudget,
            @ConfigProperty(name = "factory.decision.contradicted-threshold", defaultValue = "0.50") double contradictedThreshold,
            @ConfigProperty(name = "factory.decision.sufficient-threshold", defaultValue = "0.50") double sufficientThreshold,
            @ConfigProperty(name = "factory.decision.failure-mode-threshold", defaultValue = "0.50") double failureModeThreshold) {
        this.defaultRepairBudget = Math.max(0, defaultRepairBudget);
        this.contradictedThreshold = contradictedThreshold;
        this.sufficientThreshold = sufficientThreshold;
        this.failureModeThreshold = failureModeThreshold;
    }

    public int defaultRepairBudget() {
        return defaultRepairBudget;
    }

    /**
     * Routes the completed analysis and optional System One verdict into a single
     * {@link FactoryDecision}.
     */
    public FactoryDecision decide(AnalysisResult result, Optional<GraderVerdict> verdictOpt, RoutingContext context) {
        RoutingContext ctx = context != null ? context : new RoutingContext(0, defaultRepairBudget, false);
        if (verdictOpt == null || verdictOpt.isEmpty()) {
            return fallbackWithoutGrader(result, ctx);
        }

        GraderVerdict v = verdictOpt.get();
        boolean contradicted = v.contradicted() >= contradictedThreshold;
        boolean sufficient = v.sufficient() >= sufficientThreshold;
        FailureMode mode = v.failureMode();
        double modeProb = v.selectedFailureModeProbability();

        // 1. Operational / infrastructure failures always halt automated code repair
        //    (and open an operational issue rather than looping in the coding sandbox).
        if ((mode == FailureMode.OPERATIONAL_FAILURE && modeProb >= failureModeThreshold)
                || (!result.promote() && result.issueCategory() == IssueCategory.OPERATIONAL && !contradicted)) {
            return new FactoryDecision(FactoryAction.STOP,
                    "Operational failure detected; halting automated code repair", v);
        }

        // 2. Thin evidence never triggers code repair. On early measurements the rollout
        //    gathers more data; on a final measurement AnalysisService blocks 100% promotion.
        if (!sufficient) {
            return new FactoryDecision(FactoryAction.GATHER_MORE_EVIDENCE,
                    String.format("Evidence insufficient (P(sufficient)=%.2f < %.2f)",
                            v.sufficient(), sufficientThreshold), v);
        }

        // 3. Confirmed code defect or business regression with sufficient evidence:
        //    repair while budget remains, otherwise stop cleanly.
        boolean repairableMode = (mode == FailureMode.CODE_DEFECT || mode == FailureMode.BUSINESS_REGRESSION)
                && modeProb >= failureModeThreshold;
        boolean uncontradictedCodeRollback = !result.promote() && !contradicted
                && result.issueCategory() != IssueCategory.OPERATIONAL;

        if (repairableMode || uncontradictedCodeRollback) {
            if (!ctx.budgetRemaining()) {
                return new FactoryDecision(FactoryAction.STOP,
                        String.format("Repair budget exhausted (%d/%d attempts)", ctx.attempt(), ctx.repairBudget()), v);
            }
            String defectLabel = mode == FailureMode.BUSINESS_REGRESSION
                    ? "business metric regression" : "code defect";
            return new FactoryDecision(FactoryAction.REPAIR,
                    String.format("Sufficient evidence of %s (attempt %d/%d)",
                            defectLabel, ctx.attempt() + 1, ctx.repairBudget()), v);
        }

        // 4. Unresolved contradiction (for example LLM rolled back a healthy canary, or
        //    promoted despite an unexplained dispute) halts autonomous promotion.
        if (contradicted) {
            return new FactoryDecision(FactoryAction.STOP,
                    String.format("Conclusion contradicted by evidence (P(contradicted)=%.2f)",
                            v.contradicted()), v);
        }

        // 5. Healthy canary with sufficient, uncontradicted evidence.
        return new FactoryDecision(FactoryAction.PROMOTE,
                String.format("Evidence supports promotion (P(sufficient)=%.2f, P(contradicted)=%.2f)",
                        v.sufficient(), v.contradicted()), v);
    }

    private FactoryDecision fallbackWithoutGrader(AnalysisResult result, RoutingContext ctx) {
        if (result.promote()) {
            return new FactoryDecision(FactoryAction.PROMOTE,
                    "Grader unavailable; following analysis promote decision", null);
        }
        if (result.issueCategory() == IssueCategory.OPERATIONAL) {
            return new FactoryDecision(FactoryAction.STOP,
                    "Grader unavailable; operational failure requires escalation issue", null);
        }
        if (!ctx.budgetRemaining()) {
            return new FactoryDecision(FactoryAction.STOP,
                    String.format("Grader unavailable; repair budget exhausted (%d/%d attempts)",
                            ctx.attempt(), ctx.repairBudget()), null);
        }
        return new FactoryDecision(FactoryAction.REPAIR,
                String.format("Grader unavailable; delegating repair (attempt %d/%d)",
                        ctx.attempt() + 1, ctx.repairBudget()), null);
    }
}
