package dev.kevindubois.rollout.agent.analysis;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates the structure of the labelled evaluation and calibration holdout sets.
 * Always runs; calls no model.
 */
class AnalysisEvalSetTest {

    private static final Set<String> VALID_ACTIONS = Arrays.stream(FactoryAction.values())
            .map(FactoryAction::wireName)
            .collect(Collectors.toSet());

    @Test
    void evalCasesAreWellFormed() {
        validateSet("/analysis-eval.json");
        validateSet("/calibration-holdout.json");
    }

    private void validateSet(String resourcePath) {
        List<AnalysisEvalCases.EvalCase> cases = AnalysisEvalCases.load(resourcePath);

        assertFalse(cases.isEmpty(), resourcePath + " must contain at least one case");

        for (AnalysisEvalCases.EvalCase evalCase : cases) {
            String name = evalCase.name();
            assertFalse(name.isBlank(), "every case needs a name");

            assertTrue(evalCase.diagnosticReport().startsWith("=== LOG DIAGNOSTIC REPORT ==="),
                    name + ": diagnosticReport must match the DiagnosticsDataAgent format");
            assertTrue(evalCase.rolloutReport().startsWith("=== ROLLOUT STATUS REPORT ==="),
                    name + ": rolloutReport must match the RolloutStatusDataAgent format");
            assertTrue(evalCase.metricsReport().startsWith("=== METRICS REPORT ==="),
                    name + ": metricsReport must match the MetricsDataAgent format");

            AnalysisEvalCases.Expected expected = evalCase.expected();
            assertNotNull(expected, name + ": expected block is required");
            assertNotNull(expected.promote(), name + ": promote expectation is required");

            if (expected.issueCategory() != null) {
                IssueCategory.valueOf(expected.issueCategory());
            }
            if (expected.minConfidence() != null) {
                assertTrue(expected.minConfidence() >= 0 && expected.minConfidence() <= 100,
                        name + ": minConfidence must be 0-100");
            }
            if (expected.expectedAction() != null) {
                assertTrue(VALID_ACTIONS.contains(expected.expectedAction()),
                        name + ": invalid expectedAction " + expected.expectedAction());
            }
            if (expected.expectedFailureMode() != null) {
                assertTrue(FailureMode.fromChoice(expected.expectedFailureMode()).isPresent(),
                        name + ": invalid expectedFailureMode " + expected.expectedFailureMode());
            }
        }
    }

    @Test
    void evalCoversCoreScenarios() {
        List<String> names = AnalysisEvalCases.load().stream()
                .map(AnalysisEvalCases.EvalCase::name)
                .toList();

        assertTrue(names.contains("healthy-canary"));
        assertTrue(names.contains("npe-in-canary"));
        assertTrue(names.contains("memory-leak-in-canary"));
        assertTrue(names.contains("latency-drift-in-canary"));
        assertTrue(names.contains("silent-business-regression-zero-signups-30s-window"));
        assertTrue(names.contains("operational-oom-killed-canary"));
        assertTrue(names.contains("healthy-canary-benign-warnings"));
        assertTrue(names.stream().anyMatch(n -> n.startsWith("early-canary")));
    }
}
