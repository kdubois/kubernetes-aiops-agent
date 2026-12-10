package dev.kevindubois.rollout.agent.analysis;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Loads the labelled evaluation cases from src/test/resources/analysis-eval.json
 * and combines their report sections the way DataCombinerAgent does.
 */
final class AnalysisEvalCases {

    record Expected(
            Boolean promote,
            String issueCategory,
            Integer minConfidence,
            String rootCauseContains,
            String expectedAction,
            String expectedFailureMode,
            Boolean evidenceSufficient
    ) {
    }

    record EvalCase(String name, String diagnosticReport, String rolloutReport, String metricsReport,
            String operatorNotes, Expected expected) {

        /** Operator notes to forward with the request; empty when the case has none. */
        String notes() {
            return operatorNotes != null ? operatorNotes : "";
        }
    }

    record EvalFile(String description, List<EvalCase> cases) {
    }

    private static final ObjectMapper MAPPER = new JsonMapper();

    private AnalysisEvalCases() {
    }

    static List<EvalCase> load() {
        return load("/analysis-eval.json");
    }

    static List<EvalCase> load(String resourcePath) {
        try (InputStream in = AnalysisEvalCases.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException(resourcePath + " not found on the classpath");
            }
            List<EvalCase> cases = MAPPER.readValue(in, EvalFile.class).cases();
            if (cases == null) {
                throw new IllegalStateException(resourcePath + " contains no cases");
            }
            return cases;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + resourcePath, e);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to parse " + resourcePath, e);
        }
    }

    static String diagnosticData(EvalCase evalCase) {
        return evalCase.diagnosticReport() + "\n\n" + evalCase.rolloutReport() + "\n\n" + evalCase.metricsReport();
    }
}
