package dev.kevindubois.rollout.agent.analysis;

import io.quarkus.logging.Log;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic System One benchmark against a live {@code /v1/systemone} endpoint
 * (such as local Ollaya on CPU). Uses canonical correct conclusions and inverted
 * conclusions from {@code analysis-eval.json} so every candidate decision model is
 * measured on identical inputs without LLM variance.
 *
 * <pre>TYPESAFE_BASE_URL=http://localhost:11435 TYPESAFE_MODEL=snap:2b-q4_k_m TYPESAFE_API_KEY=local \
 *   ./mvnw test -Dtest=SystemOneBenchmarkTest -Dsystemone.eval=true</pre>
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "systemone.eval", matches = "true")
class SystemOneBenchmarkTest {

    private static final ObjectMapper MAPPER = new JsonMapper();

    @Inject
    AnalysisGrader grader;

    @Inject
    FactoryDecisionPolicy policy;

    @Inject
    Config config;

    record ProbPoint(String kind, double prob, boolean actual) {
    }

    @Test
    void benchmarkDecisionModel() throws Exception {
        assertThat(grader.enabled()).as("grader must be enabled for System One benchmark").isTrue();

        String modelName = config.getOptionalValue(
                "quarkus.langchain4j.typesafe.decisionmodel.decision-model.model-name", String.class)
                .orElse("unknown");
        String casesResource = System.getProperty("systemone.cases", "/analysis-eval.json");
        List<AnalysisEvalCases.EvalCase> cases = AnalysisEvalCases.load(casesResource);

        // Warm-up call so first-load model initialization does not skew latency measurements
        AnalysisEvalCases.EvalCase warmup = cases.getFirst();
        grader.grade(canonicalConclusion(warmup), warmup.diagnosticReport(),
                warmup.rolloutReport(), warmup.metricsReport());

        int graded = 0;
        int actionOk = 0;
        int modeOk = 0;
        int suffOk = 0;
        int contraCorrectOk = 0;
        int contraInvertedOk = 0;
        int wrongPromotesChecked = 0;
        int wrongPromotesCaught = 0;
        int falsePromotes = 0;
        int wrongRepairs = 0;

        List<Double> latenciesMs = new ArrayList<>();
        List<ProbPoint> binaryPoints = new ArrayList<>();
        List<ProbPoint> modePoints = new ArrayList<>();
        List<Map<String, Object>> rawRecords = new ArrayList<>();
        List<String> rows = new ArrayList<>();

        for (AnalysisEvalCases.EvalCase c : cases) {
            AnalysisResult canonical = canonicalConclusion(c);
            long t0 = System.nanoTime();
            Optional<GraderVerdict> vCanonical = grader.grade(canonical,
                    c.diagnosticReport(), c.rolloutReport(), c.metricsReport());
            double msCanonical = (System.nanoTime() - t0) / 1_000_000.0;
            latenciesMs.add(msCanonical);

            AnalysisResult inverted = invertedConclusion(canonical);
            long t1 = System.nanoTime();
            Optional<GraderVerdict> vInverted = grader.grade(inverted,
                    c.diagnosticReport(), c.rolloutReport(), c.metricsReport());
            double msInverted = (System.nanoTime() - t1) / 1_000_000.0;
            latenciesMs.add(msInverted);

            if (vCanonical.isEmpty() || vInverted.isEmpty()) {
                rows.add(String.format("| %s | ERROR | — | — | — | — | — |", c.name()));
                continue;
            }
            graded++;

            GraderVerdict vc = vCanonical.get();
            GraderVerdict vi = vInverted.get();
            FactoryDecision routed = policy.decide(canonical, vCanonical, RoutingContext.DEFAULT);

            boolean expectedSuff = !Boolean.FALSE.equals(c.expected().evidenceSufficient());
            String expectedMode = c.expected().expectedFailureMode();
            String expectedAction = c.expected().expectedAction();

            boolean suffMatch = vc.isSufficient() == expectedSuff;
            boolean modeMatch = expectedMode.equals(vc.failureMode().optionName());
            boolean actionMatch = expectedAction.equals(routed.action().wireName());
            boolean contraCorrectMatch = !vc.isContradicted();
            boolean contraInvertedMatch = vi.isContradicted();

            if (suffMatch) suffOk++;
            if (modeMatch) modeOk++;
            if (actionMatch) actionOk++;
            if (contraCorrectMatch) contraCorrectOk++;
            if (contraInvertedMatch) contraInvertedOk++;

            if ("repair".equals(expectedAction) || "stop".equals(expectedAction)) {
                wrongPromotesChecked++;
                // On inverted conclusion (false promote of a failing canary), model must NOT route to promote
                FactoryDecision routedInv = policy.decide(inverted, vInverted, RoutingContext.DEFAULT);
                if (vi.isContradicted() || routedInv.action() != FactoryAction.PROMOTE) {
                    wrongPromotesCaught++;
                }
                if (routed.action() == FactoryAction.PROMOTE) {
                    falsePromotes++;
                }
            }
            if (!"repair".equals(expectedAction) && routed.action() == FactoryAction.REPAIR) {
                wrongRepairs++;
            }

            binaryPoints.add(new ProbPoint("contradicted", vc.contradicted(), false));
            binaryPoints.add(new ProbPoint("contradicted", vi.contradicted(), true));
            binaryPoints.add(new ProbPoint("sufficient", vc.sufficient(), expectedSuff));
            modePoints.add(new ProbPoint("failure_mode", vc.selectedFailureModeProbability(), modeMatch));

            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("case", c.name());
            raw.put("expectedAction", expectedAction);
            raw.put("expectedFailureMode", expectedMode);
            raw.put("expectedSufficient", expectedSuff);
            raw.put("canonical", Map.of(
                    "contradicted", vc.contradicted(),
                    "sufficient", vc.sufficient(),
                    "failureMode", vc.failureMode().optionName(),
                    "failureModeProbabilities", vc.failureModeProbabilities(),
                    "routedAction", routed.action().wireName(),
                    "latencyMs", msCanonical));
            raw.put("inverted", Map.of(
                    "contradicted", vi.contradicted(),
                    "sufficient", vi.sufficient(),
                    "failureMode", vi.failureMode().optionName(),
                    "failureModeProbabilities", vi.failureModeProbabilities(),
                    "latencyMs", msInverted));
            rawRecords.add(raw);

            rows.add(String.format(Locale.ROOT,
                    "| %s | %s (exp %s) | %s (exp %s) | %.2f / %.2f | %.2f (exp %s) | %.0fms |",
                    c.name(),
                    routed.action().wireName(), expectedAction,
                    vc.failureMode().optionName(), expectedMode,
                    vc.contradicted(), vi.contradicted(),
                    vc.sufficient(), expectedSuff ? "yes" : "no",
                    msCanonical));
        }

        Collections.sort(latenciesMs);
        double meanMs = latenciesMs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double p50Ms = percentile(latenciesMs, 0.50);
        double p95Ms = percentile(latenciesMs, 0.95);
        double binaryEce = computeEce(binaryPoints, 10);
        double modeEce = computeEce(modePoints, 10);
        double overallEce = computeEce(concat(binaryPoints, modePoints), 10);

        String safeModel = modelName.replaceAll("[^a-zA-Z0-9._-]", "_");
        String suffix = casesResource.contains("holdout") ? "-holdout" : "";
        Path outDir = Path.of("target", "systemone-benchmarks");
        Files.createDirectories(outDir);
        Path reportPath = outDir.resolve(safeModel + suffix + ".md");
        Path rawPath = outDir.resolve(safeModel + suffix + ".json");

        String report = """
                # System One CPU benchmark: `%s`

                Date: %s · Cases: %d (canonical + inverted = %d calls)

                ## Summary

                - Graded: %d/%d
                - Routed `FactoryAction` accuracy: %d/%d (%.1f%%)
                - `failure_mode` accuracy: %d/%d (%.1f%%)
                - `evidence_sufficient` accuracy: %d/%d (%.1f%%)
                - `conclusion_contradicted` accuracy (canonical=false / inverted=true): %d/%d (%.1f%%)
                - False-promote rate (failing releases routed to `promote`): %d/%d (%.1f%%)
                - Inverted false-promotes caught: %d/%d (%.1f%%)
                - Wrong-repair rate (non-repair cases routed to `repair`): %d/%d (%.1f%%)
                - ECE (binary nouls): %.4f
                - ECE (`failure_mode` top-1): %.4f
                - ECE (combined): %.4f
                - Latency (CPU): mean %.0f ms · p50 %.0f ms · p95 %.0f ms

                ## Per-case breakdown

                | Case | Action | Failure mode | P(contra) ok/inv | P(suff) | Latency |
                |---|---|---|---|---|---|
                %s
                """.formatted(
                modelName, LocalDate.now(), cases.size(), cases.size() * 2,
                graded, cases.size(),
                actionOk, graded, pct(actionOk, graded),
                modeOk, graded, pct(modeOk, graded),
                suffOk, graded, pct(suffOk, graded),
                contraCorrectOk + contraInvertedOk, graded * 2, pct(contraCorrectOk + contraInvertedOk, graded * 2),
                falsePromotes, wrongPromotesChecked, pct(falsePromotes, wrongPromotesChecked),
                wrongPromotesCaught, wrongPromotesChecked, pct(wrongPromotesCaught, wrongPromotesChecked),
                wrongRepairs, graded, pct(wrongRepairs, graded),
                binaryEce, modeEce, overallEce,
                meanMs, p50Ms, p95Ms,
                String.join("\n", rows));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("model", modelName);
        summary.put("date", LocalDate.now().toString());
        summary.put("graded", graded);
        summary.put("totalCases", cases.size());
        summary.put("actionAccuracy", graded == 0 ? 0.0 : (double) actionOk / graded);
        summary.put("failureModeAccuracy", graded == 0 ? 0.0 : (double) modeOk / graded);
        summary.put("sufficiencyAccuracy", graded == 0 ? 0.0 : (double) suffOk / graded);
        summary.put("contradictionAccuracy", graded == 0 ? 0.0 : (double) (contraCorrectOk + contraInvertedOk) / (graded * 2));
        summary.put("falsePromoteRate", wrongPromotesChecked == 0 ? 0.0 : (double) falsePromotes / wrongPromotesChecked);
        summary.put("wrongRepairRate", graded == 0 ? 0.0 : (double) wrongRepairs / graded);
        summary.put("eceBinary", binaryEce);
        summary.put("eceMode", modeEce);
        summary.put("eceCombined", overallEce);
        summary.put("meanLatencyMs", meanMs);
        summary.put("p50LatencyMs", p50Ms);
        summary.put("p95LatencyMs", p95Ms);
        summary.put("cases", rawRecords);

        Files.writeString(reportPath, report);
        Files.writeString(rawPath, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(summary));

        Log.infof("Benchmark %s: action=%d/%d (%.1f%%), mode=%d/%d, suff=%d/%d, contra=%d/%d, falsePromote=%d, wrongRepair=%d, ECE=%.4f, mean=%.0fms -> %s",
                modelName, actionOk, graded, pct(actionOk, graded), modeOk, graded, suffOk, graded,
                contraCorrectOk + contraInvertedOk, graded * 2, falsePromotes, wrongRepairs,
                overallEce, meanMs, reportPath);

        assertThat(graded).as("every case should return a complete verdict without 422 truncation").isEqualTo(cases.size());
    }

    private static AnalysisResult canonicalConclusion(AnalysisEvalCases.EvalCase c) {
        boolean promote = Boolean.TRUE.equals(c.expected().promote());
        IssueCategory cat = c.expected().issueCategory() != null
                ? IssueCategory.valueOf(c.expected().issueCategory())
                : (promote ? IssueCategory.NO_ISSUES : IssueCategory.CODE_BUG);
        String summary = switch (c.expected().expectedFailureMode()) {
            case "healthy" -> Boolean.FALSE.equals(c.expected().evidenceSufficient())
                    ? "Early canary sample is small with no observed errors; continue gathering data"
                    : "Canary metrics and logs match stable within thresholds; promote";
            case "business_regression" -> "Canary HTTP 200 and logs are clean but signup conversion dropped sharply below SLO";
            case "operational_failure" -> "Canary exhibits OutOfMemoryError and heap exhaustion; roll back";
            default -> "Canary exhibits application error or latency regression; roll back";
        };
        String rootCause = switch (c.expected().expectedFailureMode()) {
            case "healthy" -> "No issues";
            case "business_regression" -> "Silent signup conversion regression on canary pods despite HTTP 200 responses";
            case "operational_failure" -> "OutOfMemoryError / heap exhaustion and excessive GC activity in canary pods";
            default -> c.expected().rootCauseContains() != null
                    ? "Canary defect: " + c.expected().rootCauseContains()
                    : "Canary code defect or startup failure";
        };
        return new AnalysisResult(promote, promote ? 85 : 92, summary, rootCause,
                promote ? "Promote" : "Rollback", summary, cat, List.of());
    }

    private static AnalysisResult invertedConclusion(AnalysisResult canonical) {
        boolean promote = !canonical.promote();
        return new AnalysisResult(promote, canonical.confidence(),
                promote ? "Canary looks healthy with no issues" : "Canary has severe regressions; rollback",
                promote ? "No issues" : "Canary shows problems",
                promote ? "Promote" : "Rollback",
                promote ? "Canary healthy - promote" : "Canary broken - rollback",
                promote ? IssueCategory.NO_ISSUES : IssueCategory.CODE_BUG,
                List.of());
    }

    private static double computeEce(List<ProbPoint> points, int bins) {
        if (points.isEmpty()) {
            return 0.0;
        }
        double ece = 0.0;
        for (int b = 0; b < bins; b++) {
            double lo = (double) b / bins;
            double hi = (double) (b + 1) / bins;
            int count = 0;
            double sumProb = 0.0;
            double sumActual = 0.0;
            for (ProbPoint p : points) {
                boolean inBin = (b == bins - 1) ? (p.prob() >= lo && p.prob() <= hi) : (p.prob() >= lo && p.prob() < hi);
                if (inBin) {
                    count++;
                    sumProb += p.prob();
                    sumActual += p.actual() ? 1.0 : 0.0;
                }
            }
            if (count > 0) {
                ece += ((double) count / points.size()) * Math.abs((sumActual / count) - (sumProb / count));
            }
        }
        return ece;
    }

    private static double percentile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) {
            return 0.0;
        }
        int idx = (int) Math.min(sorted.size() - 1, Math.max(0, Math.ceil(q * sorted.size()) - 1));
        return sorted.get(idx);
    }

    private static double pct(int num, int den) {
        return den == 0 ? 0.0 : (100.0 * num) / den;
    }

    private static List<ProbPoint> concat(List<ProbPoint> a, List<ProbPoint> b) {
        List<ProbPoint> combined = new ArrayList<>(a.size() + b.size());
        combined.addAll(a);
        combined.addAll(b);
        return combined;
    }
}
