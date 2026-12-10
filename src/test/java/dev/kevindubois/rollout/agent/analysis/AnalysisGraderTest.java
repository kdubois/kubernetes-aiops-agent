package dev.kevindubois.rollout.agent.analysis;

import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.FieldsInput;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AnalysisGraderTest {

    private static final ObjectMapper MAPPER = new JsonMapper();

    private final DecisionModel model = mock(DecisionModel.class);

    private static AnalysisResult result(int confidence) {
        return new AnalysisResult(true, confidence, "analysis", "rootCause",
                "remediation", "summary", IssueCategory.NO_ISSUES, List.of());
    }

    private void stubAnswers(double contradiction, double sufficiency, String mode, double modeProb) {
        when(model.decide(any(DecisionRequest.class))).thenReturn(DecisionResponse.builder()
                .answers(Map.of(
                        AnalysisGrader.CONTRADICTION_ID, YesNoAnswer.from(contradiction),
                        AnalysisGrader.SUFFICIENCY_ID, YesNoAnswer.from(sufficiency),
                        AnalysisGrader.FAILURE_MODE_ID, ChoiceAnswer.builder()
                                .value(mode)
                                .confidence(modeProb)
                                .probabilities(Map.of(mode, modeProb))
                                .build()))
                .build());
    }

    @Test
    void contradictedConclusionLandsInTheDisputedBand() {
        stubAnswers(0.8, 0.9, "code_defect", 0.92);

        Optional<GraderVerdict> verdict = new AnalysisGrader(model, true)
                .grade(result(90), "diagnostics", "rollout-status", "metrics");

        assertThat(verdict).isPresent();
        assertThat(verdict.get().supportedProbability()).isLessThan(0.30);
        assertThat(verdict.get().failureMode()).isEqualTo(FailureMode.CODE_DEFECT);
    }

    @Test
    void thinEvidenceLandsInTheNeutralBand() {
        stubAnswers(0.1, 0.2, "healthy", 0.85);

        Optional<GraderVerdict> verdict = new AnalysisGrader(model, true)
                .grade(result(85), "diagnostics", "rollout-status", "metrics");

        assertThat(verdict).isPresent();
        assertThat(verdict.get().supportedProbability()).isBetween(0.30, 0.50);
        assertThat(verdict.get().isSufficient()).isFalse();
    }

    @Test
    void verifiedConclusionLandsInTheSupportedBand() {
        stubAnswers(0.1, 0.9, "healthy", 0.95);

        Optional<GraderVerdict> verdict = new AnalysisGrader(model, true)
                .grade(result(90), "diagnostics", "rollout-status", "metrics");

        assertThat(verdict).isPresent();
        assertThat(verdict.get().supportedProbability()).isGreaterThanOrEqualTo(0.50);
        assertThat(verdict.get().failureMode()).isEqualTo(FailureMode.HEALTHY);
    }

    @Test
    void asksThreeAtomicQuestionsWithExplicitCriteriaOverStructuredJsonState() throws Exception {
        stubAnswers(0.1, 0.9, "healthy", 0.95);

        new AnalysisGrader(model, true, 750).grade(result(85),
                "STABLE POD: app-stable - Running\nSTABLE LOGS:\nINFO ok\nCANARY POD: app-canary - Running\nCANARY LOGS:\nINFO ok\n",
                "=== ROLLOUT STATUS REPORT ===\nPHASE: Progressing\nTRAFFIC: canary 30%, stable 70%\n=== END ===",
                "=== METRICS REPORT ===\nSTABLE METRICS: totalRequests=10000\nCANARY METRICS: totalRequests=2000\n=== END ===");

        ArgumentCaptor<DecisionRequest> captor = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(model).decide(captor.capture());
        DecisionRequest request = captor.getValue();

        assertThat(request.questions()).containsOnlyKeys(
                AnalysisGrader.CONTRADICTION_ID,
                AnalysisGrader.SUFFICIENCY_ID,
                AnalysisGrader.FAILURE_MODE_ID);

        YesNoQuestion contradiction = (YesNoQuestion) request.questions().get(AnalysisGrader.CONTRADICTION_ID);
        assertThat(contradiction.yesWhen()).isNotBlank();
        assertThat(contradiction.noWhen()).isNotBlank();

        YesNoQuestion sufficiency = (YesNoQuestion) request.questions().get(AnalysisGrader.SUFFICIENCY_ID);
        assertThat(sufficiency.yesWhen()).contains("750");
        assertThat(sufficiency.noWhen()).contains("750");

        ChoiceQuestion failureMode = (ChoiceQuestion) request.questions().get(AnalysisGrader.FAILURE_MODE_ID);
        assertThat(failureMode.options()).containsOnlyKeys(
                "healthy", "code_defect", "business_regression", "operational_failure");

        assertThat(request.input()).isInstanceOf(FieldsInput.class);
        Map<String, Object> fields = ((FieldsInput) request.input()).fields();
        assertThat(fields).containsOnlyKeys("thresholds", "checks", "rollout", "metrics", "logs");

        String serialized = MAPPER.writeValueAsString(fields);
        // Must stay comfortably under 700 tokens (~2,400 chars) for 1,024-token encoder models
        assertThat(serialized.length()).isLessThan(2400);
        assertThat(serialized).contains("750").contains("totalRequests=2000");
        assertThat(contradiction.text()).contains("PROMOTE");
    }

    @Test
    void everyEvalCaseStateStaysUnder700TokenBudget() throws Exception {
        AnalysisGrader grader = new AnalysisGrader(model, true);
        for (AnalysisEvalCases.EvalCase c : AnalysisEvalCases.load()) {
            AnalysisResult r = new AnalysisResult(
                    Boolean.TRUE.equals(c.expected().promote()),
                    85,
                    "summary analysis",
                    "root cause",
                    "action",
                    "short summary",
                    c.expected().issueCategory() != null
                            ? IssueCategory.valueOf(c.expected().issueCategory())
                            : IssueCategory.NO_ISSUES,
                    List.of());
            Map<String, Object> fields = grader.stateFields(r,
                    c.diagnosticReport(), c.rolloutReport(), c.metricsReport());
            String json = MAPPER.writeValueAsString(fields);
            // ~3.5 chars/token conservative upper bound: 700 tokens ~= 2,450 chars
            assertThat(json.length())
                    .as("serialized grader state for case %s", c.name())
                    .isLessThan(2400);
        }
    }

    @Test
    void truncatesLargeInputsWhilePreservingMetricsAndConclusion() throws Exception {
        stubAnswers(0.5, 0.5, "code_defect", 0.8);

        new AnalysisGrader(model, true).grade(result(85),
                "STABLE LOGS:\n" + "INFO quiet\n".repeat(3_000)
                        + "CANARY LOGS:\n" + "ERROR something failed\n".repeat(2_000),
                "y".repeat(50_000),
                "error rate: canary 0.5% vs stable 1.0%; p95 47ms vs 48ms");

        ArgumentCaptor<DecisionRequest> captor = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(model).decide(captor.capture());
        String serialized = MAPPER.writeValueAsString(((FieldsInput) captor.getValue().input()).fields());

        assertThat(serialized.length()).isLessThan(2400);
        assertThat(serialized)
                .contains("error rate: canary 0.5% vs stable 1.0%")
                .contains("CANARY LOGS:")
                .contains("ERROR something failed")
                .doesNotContain("INFO quiet");
    }

    @Test
    void keyConfiguredEnablesSelfHostedBaseUrlWithoutCloudKey() {
        Config selfHosted = mock(Config.class);
        when(selfHosted.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.base-url", String.class))
                .thenReturn(Optional.of("http://ollaya.openshift-gitops.svc.cluster.local:11435"));
        when(selfHosted.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.api-key", String.class))
                .thenReturn(Optional.of("missing"));

        assertThat(AnalysisGrader.keyConfigured(selfHosted)).isTrue();

        Config hostedMissing = mock(Config.class);
        when(hostedMissing.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.base-url", String.class))
                .thenReturn(Optional.of("https://api.typesafe.ai"));
        when(hostedMissing.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.api-key", String.class))
                .thenReturn(Optional.of("missing"));

        assertThat(AnalysisGrader.keyConfigured(hostedMissing)).isFalse();

        Config hostedWithKey = mock(Config.class);
        when(hostedWithKey.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.base-url", String.class))
                .thenReturn(Optional.of("https://api.typesafe.ai"));
        when(hostedWithKey.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.api-key", String.class))
                .thenReturn(Optional.of("ts_live_123"));

        assertThat(AnalysisGrader.keyConfigured(hostedWithKey)).isTrue();
    }

    @Test
    void modelFailureOrPartialAnswerFallsBackToEmpty() {
        when(model.decide(any(DecisionRequest.class))).thenReturn(DecisionResponse.builder()
                .answers(Map.of(AnalysisGrader.CONTRADICTION_ID, YesNoAnswer.from(0.5)))
                .build());

        assertThat(new AnalysisGrader(model, true).grade(result(90), "diagnostics", "rollout-status", "metrics"))
                .isEmpty();

        when(model.decide(any(DecisionRequest.class))).thenThrow(new RuntimeException("timeout"));

        assertThat(new AnalysisGrader(model, true).grade(result(90), "diagnostics", "rollout-status", "metrics"))
                .isEmpty();
    }

    @Test
    void extractsDeterministicThresholdBreachesFromMetricsReport() {
        AnalysisGrader grader = new AnalysisGrader(model, true, 500);

        Map<String, Object> latencyChecks = grader.extractMetricChecks("""
                === METRICS REPORT ===
                STABLE METRICS: totalRequests=10000, successRate=99.50%, errorRate=0.50%, p95=45.0ms, p99=120.0ms
                CANARY METRICS: totalRequests=3000, successRate=99.10%, errorRate=0.90%, p95=250.0ms, p99=300.0ms
                === END ===""");
        assertThat(latencyChecks.get("meets_sample_floor")).isEqualTo(true);
        assertThat(latencyChecks.get("p95_ratio")).isEqualTo(5.56);
        assertThat(latencyChecks.get("breaches").toString())
                .contains("p95_latency_exceeds_1.5x", "p99_latency_exceeds_2.0x");

        Map<String, Object> businessChecks = grader.extractMetricChecks("""
                === METRICS REPORT ===
                STABLE METRICS: totalRequests=12000, successRate=99.60%, errorRate=0.40%, p95=45.0ms, p99=110.0ms
                CANARY METRICS: totalRequests=1200, successRate=99.60%, errorRate=0.40%, p95=46.0ms, p99=112.0ms
                BUSINESS METRICS: stable signupConversionRate=42.0% (504/1200), canary signupConversionRate=0.0% (0/320), z=-14.2, SLO>=30.0%
                === END ===""");
        assertThat(businessChecks.get("breaches").toString()).contains("business_conversion_below_slo");

        Map<String, Object> thinChecks = grader.extractMetricChecks("""
                === METRICS REPORT ===
                STABLE METRICS: totalRequests=10000, successRate=99.50%, errorRate=0.50%, p95=45.0ms, p99=120.0ms
                CANARY METRICS: totalRequests=150, successRate=98.00%, errorRate=2.00%, p95=52.0ms, p99=130.0ms
                === END ===""");
        assertThat(thinChecks.get("meets_sample_floor")).isEqualTo(false);
        assertThat(thinChecks.get("breaches")).isEqualTo("none");
    }

    @Test
    void disabledGraderNeverCallsTheModel() {
        assertThat(new AnalysisGrader(model, false).grade(result(90), "diagnostics", "rollout-status", "metrics"))
                .isEmpty();
        verifyNoInteractions(model);
    }
}
