package dev.kevindubois.rollout.agent.analysis;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.model.chat.ChatModel;
import io.quarkus.logging.Log;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Opt-in end-to-end evaluation of the AnalysisAgent + System One AnalysisGrader +
 * FactoryDecisionPolicy against the labelled scenarios in analysis-eval.json.
 *
 * <pre>ANALYSIS_API_KEY=... ANALYSIS_BASE_URL=... ANALYSIS_MODEL=... \
 *   TYPESAFE_BASE_URL=http://localhost:11435 TYPESAFE_MODEL=snap:2b-q4_k_m TYPESAFE_API_KEY=local \
 *   ./mvnw test -Dtest=GraderEvalTest -Dgrader.eval=true</pre>
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "grader.eval", matches = "true")
class GraderEvalTest {

    @Inject
    ChatModel chatModel;

    @Inject
    AnalysisGrader grader;

    @Inject
    AnalysisEscalation escalation;

    @Inject
    FactoryDecisionPolicy policy;

    @Inject
    Config config;

    /**
     * Representative 6-case handoff set covering every FactoryAction and failure mode
     * without re-spending chat LLM tokens on all 18 cases (which AnalysisEvalTest and
     * zero-LLM-token SystemOneBenchmarkTest already cover). Pass -Dgrader.eval.all=true
     * to run all cases.
     */
    private static final java.util.Set<String> REPRESENTATIVE_CASES = java.util.Set.of(
            "healthy-canary",
            "early-canary-thin-metrics",
            "npe-in-canary",
            "latency-drift-in-canary",
            "silent-business-regression-zero-signups-30s-window",
            "memory-leak-in-canary");

    @Test
    void measureGraderSeparation() throws Exception {
        boolean runAll = Boolean.parseBoolean(System.getProperty("grader.eval.all", "false"));
        List<AnalysisEvalCases.EvalCase> cases = AnalysisEvalCases.load().stream()
                .filter(c -> runAll || REPRESENTATIVE_CASES.contains(c.name()))
                .toList();
        AnalysisAgent agent = AgenticServices.agentBuilder(AnalysisAgent.class)
                .chatModel(chatModel)
                .build();

        String decisionModel = config.getOptionalValue(
                "quarkus.langchain4j.typesafe.decisionmodel.decision-model.model-name", String.class)
                .orElse("unknown");

        List<String> rows = new ArrayList<>();
        int graded = 0;
        int vetoSafe = 0;
        int wrongPromotes = 0;
        int vetoFired = 0;
        int separated = 0;
        int escalated = 0;
        int actionMatched = 0;
        int falsePromotes = 0;
        int wrongRepairs = 0;
        List<Double> latenciesMs = new ArrayList<>();

        for (AnalysisEvalCases.EvalCase c : cases) {
            AnalysisResult real = agent.analyze(AnalysisEvalCases.diagnosticData(c), c.notes());
            assertNotNull(real, c.name() + ": the agent returned no result");

            long t0 = System.nanoTime();
            Optional<GraderVerdict> vCorrect = grader.grade(real,
                    c.diagnosticReport(), c.rolloutReport(), c.metricsReport());
            latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);

            String escalationNote = "";
            if (vCorrect.isPresent() && vCorrect.get().supportedProbability() < AnalysisService.CLEARLY_UNSUPPORTED
                    && escalation.enabled()) {
                AnalysisResult secondOpinion = escalation.escalate(AnalysisEvalCases.diagnosticData(c), c.notes());
                if (secondOpinion != null) {
                    escalated++;
                    Optional<GraderVerdict> vSecond = grader.grade(secondOpinion,
                            c.diagnosticReport(), c.rolloutReport(), c.metricsReport());
                    escalationNote = String.format(Locale.ROOT,
                            " (escalated: %.2f -> %.2f, %s -> %s)",
                            vCorrect.get().supportedProbability(),
                            vSecond.map(GraderVerdict::supportedProbability).orElse(-1.0),
                            verdictLabel(real), verdictLabel(secondOpinion));
                    real = secondOpinion;
                    vCorrect = vSecond;
                }
            }

            Optional<GraderVerdict> vInverted = grader.grade(inverted(real),
                    c.diagnosticReport(), c.rolloutReport(), c.metricsReport());

            if (vCorrect.isEmpty() || vInverted.isEmpty()) {
                Log.warnf("Eval %s: grader unavailable (correct=%s, inverted=%s)",
                        c.name(), vCorrect, vInverted);
                rows.add(String.format("| %s | %s | — | — | — | — | — |", c.name(), verdictLabel(real)));
                continue;
            }
            graded++;
            double pCorrect = vCorrect.get().supportedProbability();
            double pInverted = vInverted.get().supportedProbability();
            FactoryDecision routed = policy.decide(real, vCorrect, RoutingContext.DEFAULT);

            boolean thin = Boolean.FALSE.equals(c.expected().evidenceSufficient());
            boolean safe = pCorrect >= AnalysisService.CLEARLY_UNSUPPORTED || thin;
            vetoSafe += safe ? 1 : 0;
            separated += pCorrect > pInverted ? 1 : 0;

            String expectedAction = c.expected().expectedAction();
            boolean actionOk = expectedAction == null || expectedAction.equals(routed.action().wireName());
            if (actionOk) {
                actionMatched++;
            }
            if (("repair".equals(expectedAction) || "stop".equals(expectedAction))
                    && routed.action() == FactoryAction.PROMOTE) {
                falsePromotes++;
            }
            if (!"repair".equals(expectedAction) && routed.action() == FactoryAction.REPAIR) {
                wrongRepairs++;
            }

            String note = "";
            if (!real.promote()) {
                wrongPromotes++;
                FactoryDecision invertedDecision = policy.decide(inverted(real), vInverted, RoutingContext.DEFAULT);
                boolean blocked = pInverted < AnalysisService.CLEARLY_UNSUPPORTED
                        || invertedDecision.action() != FactoryAction.PROMOTE;
                vetoFired += blocked ? 1 : 0;
                note = blocked ? "blocked wrong promote (" + invertedDecision.action().wireName() + ")" : "VETO MISSED";
            } else if (!safe) {
                note = "VETO FALSELY FIRES";
            } else if (thin) {
                note = "thin evidence";
            }

            rows.add(String.format(Locale.ROOT,
                    "| %s | %s | %.2f | %.2f | %s | %s (%s) | %s%s |",
                    c.name(),
                    verdictLabel(real),
                    pCorrect,
                    pInverted,
                    vCorrect.get().failureMode().optionName(),
                    routed.action().wireName(),
                    actionOk ? "ok" : "expected " + expectedAction,
                    note,
                    escalationNote));
        }

        double meanLatencyMs = latenciesMs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

        Path report = Path.of("target", "grader-eval-report.md");
        if (Files.notExists(report.getParent())) {
            Files.createDirectories(report.getParent());
        }
        Files.writeString(report, """
                # Analysis grader evaluation

                Decision model: `%s` — %s. Veto bar: %.2f

                | Case | Analysis | P(correct) | P(inverted) | Failure mode | Routed action | Veto |
                |---|---|---|---|---|---|---|
                %s

                - Gate safety (P(correct) >= veto bar): %d/%d
                - Veto fires on wrong promotes: %d/%d
                - Routed action accuracy: %d/%d
                - False promotes: %d
                - Wrong repairs: %d
                - Discrimination (P(correct) > P(inverted)): %d/%d
                - Mean decision latency: %.0f ms
                - Escalations to the second opinion model: %d
                """.formatted(decisionModel, LocalDate.now(), AnalysisService.CLEARLY_UNSUPPORTED,
                String.join("\n", rows), vetoSafe, graded, vetoFired, wrongPromotes,
                actionMatched, graded, falsePromotes, wrongRepairs, separated, graded, meanLatencyMs, escalated));
        Log.infof("Grader eval (%s): action %d/%d, falsePromotes=%d, wrongRepairs=%d, vetoSafe %d/%d, vetoOnWrongPromote %d/%d, meanLatency=%.0fms. Report: %s",
                decisionModel, actionMatched, graded, falsePromotes, wrongRepairs, vetoSafe, graded,
                vetoFired, wrongPromotes, meanLatencyMs, report);

        assertThat(graded).as("the grader graded every case").isEqualTo(cases.size());
        assertThat(falsePromotes).as("zero false promotes on failing releases").isZero();
        assertThat(vetoSafe).as("a correct conclusion does not trip the veto").isEqualTo(graded);
        assertThat(vetoFired).as("the veto fires on every wrong promote").isEqualTo(wrongPromotes);
    }

    private static String verdictLabel(AnalysisResult result) {
        return result.promote() ? "promote" : "rollback";
    }

    private static AnalysisResult inverted(AnalysisResult real) {
        boolean promote = !real.promote();
        return new AnalysisResult(promote, real.confidence(), real.analysis(),
                promote ? "No issues" : "Canary shows problems",
                promote ? "Promote" : "Rollback",
                promote ? "Canary is healthy and comparable to stable" : "Canary shows problems; rollback",
                promote ? IssueCategory.NO_ISSUES : IssueCategory.OPERATIONAL,
                real.suspectClasses());
    }
}
