package dev.kevindubois.rollout.agent.analysis;

import dev.kevindubois.rollout.agent.utils.TextUtils;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import io.quarkiverse.langchain4j.ModelName;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Independent System One grader for a completed canary analysis. Sends three
 * narrow, parallel atomic questions in one {@code POST /v1/systemone} call over
 * a compact (&lt;700 token) structured JSON state:
 *
 * <ul>
 *   <li>{@code conclusion_contradicted} ({@code noul} with explicit true/false criteria)</li>
 *   <li>{@code evidence_sufficient} ({@code noul} with explicit true/false criteria)</li>
 *   <li>{@code failure_mode} ({@code choice} among {@code healthy}, {@code code_defect},
 *       {@code business_regression}, {@code operational_failure})</li>
 * </ul>
 *
 * <p>{@link FactoryDecisionPolicy} combines the returned calibrated probabilities
 * with deterministic retry-budget state in plain Java to route to {@code promote},
 * {@code gather_more_evidence}, {@code repair}, or {@code stop}.
 *
 * <p>The grader must never fail a measurement: when disabled (hosted TypeSafe URL
 * without an API key), on a call failure, or when the model omits a required
 * answer it returns empty and the caller falls back to the analysis result.
 */
@ApplicationScoped
public class AnalysisGrader {

    static final String CONTRADICTION_ID = "conclusion_contradicted";
    static final String SUFFICIENCY_ID = "evidence_sufficient";
    static final String FAILURE_MODE_ID = "failure_mode";

    static final String HOSTED_TYPESAFE_HOST = "api.typesafe.ai";

    /** Sample floor used when the analysis sample config is absent or disabled. */
    static final int DEFAULT_SAMPLE_FLOOR = 500;

    /**
     * Compact per-field budgets so the serialized JSON state stays well under
     * 700 tokens (~2,000 chars) and fits inside 1,024-token encoder models
     * (such as {@code gliclass:v4-edge} and {@code laya:typed-decisions})
     * alongside the three questions without hitting HTTP 422 STATE_TRUNCATED.
     */
    private static final int MAX_ROLLOUT_LENGTH = 220;
    private static final int MAX_METRICS_LENGTH = 650;
    private static final int MAX_DIAGNOSTIC_LENGTH = 650;

    private final DecisionModel decisionModel;
    private final boolean enabled;
    private final int minCanaryRequests;

    @Inject
    AnalysisGrader(@ModelName("decisionmodel") DecisionModel decisionModel, Config config) {
        this(decisionModel, keyConfigured(config), sampleFloor(config));
    }

    AnalysisGrader(DecisionModel decisionModel, boolean enabled) {
        this(decisionModel, enabled, DEFAULT_SAMPLE_FLOOR);
    }

    AnalysisGrader(DecisionModel decisionModel, boolean enabled, int minCanaryRequests) {
        this.decisionModel = decisionModel;
        this.enabled = enabled;
        this.minCanaryRequests = minCanaryRequests > 0 ? minCanaryRequests : DEFAULT_SAMPLE_FLOOR;
        if (!enabled) {
            Log.info("Analysis grader disabled (hosted TypeSafe URL without TYPESAFE_API_KEY): "
                    + "the uncertainty gate uses the self-reported confidence");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public int minCanaryRequests() {
        return minCanaryRequests;
    }

    private static int sampleFloor(Config config) {
        return config.getOptionalValue("analysis.sample.min-requests", Integer.class)
                .filter(value -> value > 0)
                .orElse(DEFAULT_SAMPLE_FLOOR);
    }

    /**
     * Enables the grader when either an API key is configured or the endpoint
     * points at a self-hosted {@code /v1/systemone} runtime (such as Ollaya),
     * which does not require a hosted TypeSafe cloud key.
     */
    static boolean keyConfigured(Config config) {
        String baseUrl = config.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.base-url", String.class)
                .orElse("https://" + HOSTED_TYPESAFE_HOST)
                .trim()
                .toLowerCase(Locale.ROOT);
        if (!baseUrl.isBlank() && !baseUrl.contains(HOSTED_TYPESAFE_HOST)) {
            return true;
        }
        String apiKey = config.getOptionalValue("quarkus.langchain4j.typesafe.decisionmodel.api-key", String.class)
                .orElse("");
        // "missing" is the sentinel that lets the decision model bean initialize without a key
        return !apiKey.isBlank() && !"missing".equals(apiKey);
    }

    /**
     * Grades a completed analysis against the gathered evidence using three
     * parallel atomic questions.
     *
     * @param result           the analysis conclusion to grade
     * @param diagnosticReport pod and log diagnostics from the workflow
     * @param rolloutReport    rollout phase, step, and traffic weights
     * @param metricsReport    application and business metrics
     * @return the atomic System One verdict, or empty when disabled or failed
     */
    public Optional<GraderVerdict> grade(AnalysisResult result, String diagnosticReport, String rolloutReport,
            String metricsReport) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            DecisionRequest request = buildRequest(result, diagnosticReport, rolloutReport, metricsReport);
            Log.debugf("Grader state fields: %s", request.input());
            DecisionResponse response = decisionModel.decide(request);
            YesNoAnswer contradiction = response.yesNo(CONTRADICTION_ID);
            YesNoAnswer sufficiency = response.yesNo(SUFFICIENCY_ID);
            ChoiceAnswer failureModeAnswer = response.choice(FAILURE_MODE_ID);
            if (contradiction == null || sufficiency == null || failureModeAnswer == null) {
                Log.warn("Analysis grader returned incomplete answers; falling back to the self-reported confidence");
                return Optional.empty();
            }
            Optional<FailureMode> parsedMode = FailureMode.fromChoice(failureModeAnswer.value());
            if (parsedMode.isEmpty()) {
                Log.warnf("Analysis grader returned unrecognized failure_mode '%s'; falling back",
                        failureModeAnswer.value());
                return Optional.empty();
            }
            double modeConfidence = failureModeAnswer.confidence() != null
                    ? failureModeAnswer.confidence()
                    : failureModeAnswer.probabilityOf(failureModeAnswer.value());
            GraderVerdict verdict = new GraderVerdict(
                    contradiction.probability(),
                    sufficiency.probability(),
                    parsedMode.get(),
                    modeConfidence,
                    failureModeAnswer.probabilities());
            Log.infof("Grader: contradicted=%.2f sufficient=%.2f failure_mode=%s (p=%.2f) -> supported=%.2f",
                    verdict.contradicted(), verdict.sufficient(),
                    verdict.failureMode().optionName(), verdict.selectedFailureModeProbability(),
                    verdict.supportedProbability());
            return Optional.of(verdict);
        } catch (RuntimeException e) {
            Log.warnf("Analysis grader call failed (%s); falling back to the self-reported confidence", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Builds the compact structured JSON state and three parallel atomic
     * questions sent to {@code POST /v1/systemone}.
     */
    DecisionRequest buildRequest(AnalysisResult result, String diagnosticReport, String rolloutReport,
            String metricsReport) {
        return DecisionRequest.builder()
                .inputFields(stateFields(result, diagnosticReport, rolloutReport, metricsReport))
                .question(CONTRADICTION_ID, contradictionQuestion(result.promote()))
                .question(SUFFICIENCY_ID, sufficiencyQuestion())
                .question(FAILURE_MODE_ID, failureModeQuestion())
                .build();
    }

    private YesNoQuestion contradictionQuestion(boolean promote) {
        if (promote) {
            return YesNoQuestion.builder()
                    .text("The proposed action is PROMOTE. Does `checks`, `metrics`, or `logs` show a canary "
                            + "problem that contradicts PROMOTE?")
                    .yesWhen("`checks.breaches` is non-empty, or canary logs show canary-only errors, exceptions, "
                            + "crash loops, OOM/heap exhaustion, latency breach, or business conversion drop.")
                    .noWhen("`checks.breaches` is none and canary logs have no canary-only critical errors "
                            + "(few early requests, stable-only errors, or warnings shared with stable are healthy).")
                    .build();
        }
        return YesNoQuestion.builder()
                .text("The proposed action is ROLLBACK. Does `checks`, `metrics`, and `logs` actually show a "
                        + "healthy canary, contradicting ROLLBACK?")
                .yesWhen("`checks.breaches` is none and canary logs have no canary-only critical errors "
                        + "(stable-only errors or shared warnings are healthy).")
                .noWhen("`checks.breaches` is non-empty, or canary logs show canary-only errors, exceptions, "
                        + "crash loops, OOM/heap exhaustion, latency breach, or business conversion drop.")
                .build();
    }

    private YesNoQuestion sufficiencyQuestion() {
        return YesNoQuestion.builder()
                .text("Does `checks`, `metrics`, or `logs` contain enough canary observations to evaluate this "
                        + "release, rather than too few early-canary requests?")
                .yesWhen("`checks.meets_sample_floor` is true (at least " + minCanaryRequests + " canary requests), "
                        + "OR `checks.breaches` is non-empty (including `canary_metrics_unreachable`), "
                        + "OR canary logs show a crash loop, exception, or OOM/heap error.")
                .noWhen("`checks.meets_sample_floor` is false (fewer than " + minCanaryRequests + " canary requests) "
                        + "and `checks.breaches` is none and canary logs have no canary-only errors or crashes.")
                .build();
    }

    private ChoiceQuestion failureModeQuestion() {
        return ChoiceQuestion.builder()
                .text("Which behavior does the canary exhibit in `checks`, `metrics`, and `logs`?")
                .option(FailureMode.HEALTHY.optionName(),
                        "`checks.breaches` is none and logs have no canary-only critical errors (warnings shared "
                                + "with stable or stable-only errors are healthy).")
                .option(FailureMode.CODE_DEFECT.optionName(),
                        "Canary-only code exception (NullPointerException, IllegalStateException, crash loop, "
                                + "`canary_metrics_unreachable`), latency breach (`p95`/`p99`/`worst_pod_latency`), "
                                + "or elevated HTTP error rate from application code.")
                .option(FailureMode.BUSINESS_REGRESSION.optionName(),
                        "`business_conversion_below_slo` breach where canary HTTP status and logs look healthy "
                                + "but business/signup conversion dropped sharply below stable or SLO.")
                .option(FailureMode.OPERATIONAL_FAILURE.optionName(),
                        "OutOfMemoryError, `canary_heap_exhaustion`, memory leak, GC overhead warnings, "
                                + "or infrastructure/resource exhaustion.")
                .build();
    }

    /**
     * Compact structured JSON state keeping only objective telemetry (thresholds,
     * rollout phase/weights, metrics, and signal-filtered logs) well under 700
     * tokens. Deliberately omits the LLM's prose summary and root cause so the
     * System One model judges the raw evidence independently without anchoring on
     * a potentially hallucinated analysis conclusion.
     */
    Map<String, Object> stateFields(AnalysisResult result, String diagnosticReport, String rolloutReport,
            String metricsReport) {
        Map<String, Object> thresholds = new LinkedHashMap<>();
        thresholds.put("error_rate_max_delta_pp", 5);
        thresholds.put("min_success_rate_pct", 80);
        thresholds.put("max_p95_ratio", 1.5);
        thresholds.put("max_p99_ratio", 2.0);
        thresholds.put("min_canary_requests", minCanaryRequests);

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("thresholds", thresholds);
        state.put("checks", extractMetricChecks(metricsReport));
        state.put("rollout", compactReport(rolloutReport, MAX_ROLLOUT_LENGTH));
        state.put("metrics", compactReport(metricsReport, MAX_METRICS_LENGTH));
        state.put("logs", diagnosticsExcerpt(diagnosticReport));
        return state;
    }

    private static final Pattern NUMBER_FIELD = Pattern.compile("(?i)\\b([a-zA-Z0-9]+)=([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern HEAP_RATIO = Pattern.compile("(?i)heapUsed=([0-9.]+)MB/([0-9.]+)MB");
    private static final Pattern BUSINESS_LINE = Pattern.compile(
            "(?i)stable\\s+\\w+=([0-9.]+)%.*canary\\s+\\w+=([0-9.]+)%.*SLO>=([0-9.]+)%");
    private static final Pattern BUSINESS_Z = Pattern.compile("(?i)\\bz=(-?[0-9]+(?:\\.[0-9]+)?)");

    /**
     * Deterministic Java threshold checks over the quantitative metrics report.
     * Small decision models should judge semantic evidence (logs, failure mode,
     * error location) rather than perform floating-point division in weights.
     */
    Map<String, Object> extractMetricChecks(String metricsReport) {
        Map<String, Object> checks = new LinkedHashMap<>();
        if (metricsReport == null || metricsReport.isBlank()) {
            checks.put("breaches", List.of());
            return checks;
        }
        Map<String, Double> stable = new LinkedHashMap<>();
        Map<String, Double> canary = new LinkedHashMap<>();
        Map<String, Double> stableWindow = new LinkedHashMap<>();
        Map<String, Double> canaryWindow = new LinkedHashMap<>();
        boolean canaryMetricsUnreachable = false;
        Double canaryHeapPct = null;
        Double canaryConv = null;
        Double stableConv = null;
        Double businessSlo = null;
        Double businessZ = null;

        for (String rawLine : metricsReport.split("\n")) {
            String line = rawLine.trim();
            if (line.startsWith("STABLE METRICS:")) {
                parseFields(line, stable);
            } else if (line.startsWith("CANARY METRICS:")) {
                if (line.toLowerCase(Locale.ROOT).contains("failed to connect")) {
                    canaryMetricsUnreachable = true;
                }
                parseFields(line, canary);
                var hm = HEAP_RATIO.matcher(line);
                if (hm.find()) {
                    double used = Double.parseDouble(hm.group(1));
                    double max = Double.parseDouble(hm.group(2));
                    if (max > 0) {
                        canaryHeapPct = (used / max) * 100.0;
                    }
                }
            } else if (line.startsWith("STABLE WINDOW")) {
                parseFields(line, stableWindow);
            } else if (line.startsWith("CANARY WINDOW")) {
                parseFields(line, canaryWindow);
            } else if (line.startsWith("BUSINESS METRICS:")) {
                var bm = BUSINESS_LINE.matcher(line);
                if (bm.find()) {
                    stableConv = Double.parseDouble(bm.group(1));
                    canaryConv = Double.parseDouble(bm.group(2));
                    businessSlo = Double.parseDouble(bm.group(3));
                }
                var zm = BUSINESS_Z.matcher(line);
                if (zm.find()) {
                    businessZ = Double.parseDouble(zm.group(1));
                }
            }
        }

        List<String> breaches = new ArrayList<>();
        Double canaryReqs = canaryWindow.getOrDefault("requests", canary.get("totalrequests"));
        if (canaryMetricsUnreachable) {
            checks.put("canary_metrics_unreachable", true);
            breaches.add("canary_metrics_unreachable");
        } else if (canaryReqs != null) {
            long reqs = Math.round(canaryReqs);
            checks.put("canary_requests", reqs);
            checks.put("meets_sample_floor", reqs >= minCanaryRequests);
        }

        Double sErr = stableWindow.getOrDefault("errorrate", stable.get("errorrate"));
        Double cErr = canaryWindow.getOrDefault("errorrate", canary.get("errorrate"));
        if (sErr != null && cErr != null) {
            double delta = round2(cErr - sErr);
            checks.put("error_rate_delta_pp", delta);
            if (delta > 5.0) {
                breaches.add("error_rate_exceeds_threshold");
            }
        }

        Double cSuccess = canary.get("successrate");
        if (cSuccess != null && cSuccess < 80.0) {
            breaches.add("success_rate_below_80pct");
        }

        Double sP95 = stable.get("p95");
        Double cP95 = canary.get("p95");
        if (sP95 != null && cP95 != null && sP95 > 0) {
            double ratio = round2(cP95 / sP95);
            checks.put("p95_ratio", ratio);
            if (ratio > 1.5) {
                breaches.add("p95_latency_exceeds_1.5x");
            }
        }

        Double sP99 = stable.get("p99");
        Double cP99 = canary.get("p99");
        if (sP99 != null && cP99 != null && sP99 > 0) {
            double ratio = round2(cP99 / sP99);
            checks.put("p99_ratio", ratio);
            if (ratio > 2.0) {
                breaches.add("p99_latency_exceeds_2.0x");
            }
        }

        Double sWorst = stableWindow.get("worstpodlatency");
        Double cWorst = canaryWindow.get("worstpodlatency");
        if (sWorst != null && cWorst != null && sWorst > 0) {
            double ratio = round2(cWorst / sWorst);
            checks.put("worst_pod_latency_ratio", ratio);
            if (ratio > 1.5) {
                breaches.add("worst_pod_latency_exceeds_1.5x");
            }
        }

        if (canaryHeapPct != null) {
            checks.put("canary_heap_pct", round2(canaryHeapPct));
            if (canaryHeapPct >= 85.0) {
                breaches.add("canary_heap_exhaustion");
            }
        }

        if (canaryConv != null && businessSlo != null) {
            checks.put("canary_conversion_pct", canaryConv);
            checks.put("stable_conversion_pct", stableConv);
            checks.put("business_slo_pct", businessSlo);
            if (businessZ != null) {
                checks.put("business_z_score", round2(businessZ));
            }
            if (canaryConv < businessSlo || (businessZ != null && businessZ <= -1.96 && canaryConv < stableConv)) {
                breaches.add("business_conversion_below_slo");
            }
        }

        checks.put("breaches", breaches.isEmpty() ? "none" : breaches);
        return checks;
    }

    private static void parseFields(String line, Map<String, Double> target) {
        var matcher = NUMBER_FIELD.matcher(line);
        while (matcher.find()) {
            target.put(matcher.group(1).toLowerCase(Locale.ROOT), Double.parseDouble(matcher.group(2)));
        }
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static String compactReport(String report, int maxLength) {
        if (report == null || report.isBlank()) {
            return "none";
        }
        List<String> kept = new ArrayList<>();
        for (String line : report.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || (trimmed.startsWith("===") && trimmed.endsWith("==="))) {
                continue;
            }
            kept.add(trimmed);
        }
        if (kept.isEmpty()) {
            return "none";
        }
        return TextUtils.truncate(String.join("; ", kept), maxLength);
    }

    /** Lines worth grading: errors, warnings, and resource-pressure signals. */
    private static final Pattern SIGNAL_LINE =
            Pattern.compile("(?i)error|warn|exception|outofmemory|heap|gc |crash|fail|leak|killed|backoff");

    /** JVM startup flags match the signal words but carry no log signal. */
    private static final Pattern NOISE_LINE =
            Pattern.compile("-XX:|INFO exec");

    /** Section headers of the diagnostics report: which side a log line came from. */
    private static final Pattern SECTION_HEADER =
            Pattern.compile("(?i)^(STABLE|CANARY) (POD|LOGS|METRICS)");

    /**
     * Signal-focused excerpt of the log diagnostics preserving STABLE vs CANARY
     * headers while collapsing repeated log patterns and trimming to the compact
     * budget.
     */
    private String diagnosticsExcerpt(String diagnosticReport) {
        if (diagnosticReport == null || diagnosticReport.isBlank()) {
            return "none";
        }
        String[] lines = diagnosticReport.split("\n");
        LinkedHashMap<String, LinkedHashMap<String, Long>> bySection = new LinkedHashMap<>();
        String section = "";
        for (String line : lines) {
            if (SECTION_HEADER.matcher(line).find()) {
                section = line.stripTrailing();
                bySection.putIfAbsent(section, new LinkedHashMap<>());
            } else if (SIGNAL_LINE.matcher(line).find() && !NOISE_LINE.matcher(line).find()) {
                bySection.computeIfAbsent(section, k -> new LinkedHashMap<>())
                        .merge(line.trim().replaceAll("\\d+", "#"), 1L, Long::sum);
            }
        }
        if (bySection.isEmpty()) {
            return "no error/warning lines";
        }
        StringBuilder excerpt = new StringBuilder();
        for (var sec : bySection.entrySet()) {
            if (excerpt.length() >= MAX_DIAGNOSTIC_LENGTH) {
                break;
            }
            if (!excerpt.isEmpty()) {
                excerpt.append('\n');
            }
            if (!sec.getKey().isEmpty()) {
                excerpt.append(sec.getKey()).append(' ');
            }
            if (sec.getValue().isEmpty()) {
                excerpt.append("clean");
            } else {
                List<String> patterns = new ArrayList<>();
                for (var pattern : sec.getValue().entrySet()) {
                    patterns.add(pattern.getValue() + "x " + pattern.getKey());
                }
                excerpt.append(String.join(" | ", patterns));
            }
        }
        return TextUtils.truncate(excerpt.toString(), MAX_DIAGNOSTIC_LENGTH);
    }
}
