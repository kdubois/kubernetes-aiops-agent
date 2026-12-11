# Kubernetes Agent Tests

## Overview

The normal suite is unit and WireMock integration tests only: fast, isolated, zero LLM tokens, and no external dependencies or API keys. Live model evaluations are opt-in via system properties and separated by concern so you only spend tokens on what changed.

## Always-on tests (zero tokens)

| Test file | Purpose |
|-----------|---------|
| `api/AnalysisPipelineTest.java` | Full `POST /analyze` pipeline with WireMock LLM, Prometheus/Thanos, and A2A stubs (includes `gather_more_evidence`, final-measurement guard, budget exhaustion, and silent business-metric drop) |
| `api/RolloutControlResourceTest.java` | Promote/abort rollout control endpoints |
| `analysis/AnalysisGraderTest.java` | Compact (<700 token) JSON state, deterministic `checks`, 3 parallel atomic questions, `keyConfigured()` |
| `analysis/FactoryDecisionPolicyTest.java` | Deterministic routing (`promote`, `gather_more_evidence`, `repair`, `stop`), loop budgets, operational stop |
| `analysis/PauseGateTest.java` | Uncertainty pause gate decisions |
| `analysis/PrometheusDataAgentTest.java` | WireMock Thanos queries, bearer auth, graceful degradation, `LabelSelector` parsing |
| `prometheus/ConversionStatsTest.java` | Wilson 95% confidence intervals, two-proportion z-score, SLO breach checks |
| `prometheus/PrometheusClientTlsTest.java` | PEM CA bundle loading (`service-ca.crt`) and malformed PEM fallback |
| `analysis/SecondOpinionModelWiringTest.java` | The `secondopinion` named model resolves to a ChatModel bean |
| `analysis/AnalysisEvalSetTest.java` | Validates `/analysis-eval.json` and `/calibration-holdout.json` schemas |
| `k8s/K8sToolsTest.java` | Canary diagnostics and metrics tools |
| `k8s/MetricsAggregationTest.java` | Multi-pod aggregation, `sampleTooThin`, `addWindowDeltas`, counter resets, and immutable error maps |
| `observability/ActivityEventsTest.java` | Activity event payloads |
| `utils/TextUtilsTest.java` | Shared text utilities |

## Opt-in live evaluations (choose the narrowest one for your change)

| Test file | When to run | Cost | Enable with |
|-----------|-------------|------|-------------|
| `analysis/SystemOneBenchmarkTest.java` | Changing System One model, questions, or Ollaya `Modelfile` calibration | **0 LLM tokens** (local/in-cluster Ollaya CPU only) | `-Dsystemone.eval=true` (add `-Dsystemone.cases=/calibration-holdout.json` for out-of-sample ECE) |
| `analysis/AnalysisEvalTest.java` | Changing `AnalysisAgent` prompt or chat model | 18 chat LLM calls | `-Danalysis.eval=true` |
| `analysis/GraderEvalTest.java` | Changing handoff between `AnalysisAgent`, `AnalysisGrader`, escalation, and `FactoryDecisionPolicy` | 6 representative cases by default (`-Dgrader.eval.all=true` for all 18) | `-Dgrader.eval=true` |
| `analysis/EscalationSmokeTest.java` | Changing `AnalysisEscalation` or second-opinion model | 2 chat LLM calls + 2 grader calls | `-Descalation.smoke=true` |

## Running tests

```bash
# Always-on unit & WireMock suite (zero tokens)
./mvnw test

# Out-of-sample System One calibration check (zero LLM tokens)
NO_PROXY=localhost,127.0.0.1 TYPESAFE_BASE_URL=http://localhost:11435 \
  TYPESAFE_API_KEY=local TYPESAFE_MODEL=dark-factory-grader \
  ./mvnw test -Dtest=SystemOneBenchmarkTest -Dsystemone.eval=true \
  -Dsystemone.cases=/calibration-holdout.json
```

## Live cluster verification

Run `./e2e-scenarios.sh` against a connected OpenShift 4.22 cluster to verify Ollaya (`dark-factory-grader`), OpenShift User Workload Monitoring (`PodMonitor` series in Thanos Querier), Gateway API HTTPS ingress, and `smoke-test.sh` end to end.
