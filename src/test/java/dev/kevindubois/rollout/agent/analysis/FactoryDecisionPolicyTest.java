package dev.kevindubois.rollout.agent.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class FactoryDecisionPolicyTest {

    private final FactoryDecisionPolicy policy = new FactoryDecisionPolicy(3, 0.50, 0.50, 0.50);

    private static AnalysisResult result(boolean promote, IssueCategory category) {
        return new AnalysisResult(promote, 90, "analysis", "rootCause", "remediation",
                "summary", category, List.of());
    }

    @Test
    void healthyWithSufficientEvidenceRoutesToPromote() {
        GraderVerdict verdict = GraderVerdict.of(0.05, 0.92, FailureMode.HEALTHY, 0.96);

        FactoryDecision decision = policy.decide(result(true, IssueCategory.NO_ISSUES),
                Optional.of(verdict), RoutingContext.DEFAULT);

        assertThat(decision.action()).isEqualTo(FactoryAction.PROMOTE);
    }

    @Test
    void thinEvidenceRoutesToGatherMoreEvidenceEvenWhenHealthy() {
        GraderVerdict verdict = GraderVerdict.of(0.10, 0.20, FailureMode.HEALTHY, 0.85);

        FactoryDecision decision = policy.decide(result(true, IssueCategory.NO_ISSUES),
                Optional.of(verdict), RoutingContext.DEFAULT);

        assertThat(decision.action()).isEqualTo(FactoryAction.GATHER_MORE_EVIDENCE);
    }

    @Test
    void silentBusinessRegressionRoutesToRepairWhenBudgetRemains() {
        GraderVerdict verdict = GraderVerdict.of(0.08, 0.90, FailureMode.BUSINESS_REGRESSION, 0.94);

        FactoryDecision decision = policy.decide(result(false, IssueCategory.CODE_BUG),
                Optional.of(verdict), new RoutingContext(1, 3, false));

        assertThat(decision.action()).isEqualTo(FactoryAction.REPAIR);
    }

    @Test
    void repairBudgetExhaustionRoutesToStop() {
        GraderVerdict verdict = GraderVerdict.of(0.05, 0.95, FailureMode.CODE_DEFECT, 0.96);

        FactoryDecision decision = policy.decide(result(false, IssueCategory.CODE_BUG),
                Optional.of(verdict), new RoutingContext(3, 3, false));

        assertThat(decision.action()).isEqualTo(FactoryAction.STOP);
        assertThat(decision.reason()).contains("budget exhausted");
    }

    @Test
    void operationalFailureAlwaysRoutesToStop() {
        GraderVerdict verdict = GraderVerdict.of(0.05, 0.95, FailureMode.OPERATIONAL_FAILURE, 0.93);

        FactoryDecision decision = policy.decide(result(false, IssueCategory.OPERATIONAL),
                Optional.of(verdict), new RoutingContext(0, 3, false));

        assertThat(decision.action()).isEqualTo(FactoryAction.STOP);
    }

    @Test
    void contradictedFalsePromoteOnBusinessRegressionRoutesToRepair() {
        GraderVerdict verdict = GraderVerdict.of(0.92, 0.90, FailureMode.BUSINESS_REGRESSION, 0.91);

        FactoryDecision decision = policy.decide(result(true, IssueCategory.NO_ISSUES),
                Optional.of(verdict), new RoutingContext(0, 3, false));

        assertThat(decision.action()).isEqualTo(FactoryAction.REPAIR);
    }

    @Test
    void fallbackWithoutGraderHonorsCategoryAndBudget() {
        assertThat(policy.decide(result(true, IssueCategory.NO_ISSUES), Optional.empty(), RoutingContext.DEFAULT).action())
                .isEqualTo(FactoryAction.PROMOTE);
        assertThat(policy.decide(result(false, IssueCategory.CODE_BUG), Optional.empty(), new RoutingContext(0, 2, false)).action())
                .isEqualTo(FactoryAction.REPAIR);
        assertThat(policy.decide(result(false, IssueCategory.CODE_BUG), Optional.empty(), new RoutingContext(2, 2, false)).action())
                .isEqualTo(FactoryAction.STOP);
        assertThat(policy.decide(result(false, IssueCategory.OPERATIONAL), Optional.empty(), RoutingContext.DEFAULT).action())
                .isEqualTo(FactoryAction.STOP);
    }
}
