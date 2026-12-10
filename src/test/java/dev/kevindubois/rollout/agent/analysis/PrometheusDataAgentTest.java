package dev.kevindubois.rollout.agent.analysis;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.kevindubois.rollout.agent.prometheus.PrometheusClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

class PrometheusDataAgentTest {

    private static final ObjectMapper MAPPER = new JsonMapper();
    private static WireMockServer wireMock;

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMock.start();
    }

    @AfterAll
    static void stopWireMock() {
        if (wireMock != null) {
            wireMock.stop();
        }
    }

    @BeforeEach
    void resetWireMock() {
        wireMock.resetAll();
    }

    @Test
    void disabledPrometheusDegradesGracefullyToEmptyReport() {
        PrometheusClient disabled = new PrometheusClient(
                Optional.empty(), 5, "", "", "1m",
                "signup_attempts_total", "signup_completed_total", 0.30, 30, MAPPER);

        assertThat(disabled.enabled()).isFalse();
        String report = PrometheusDataAgent.gatherBusinessMetrics(
                disabled, "quarkus-demo", "role=stable", "role=canary");
        assertThat(report).isEmpty();
    }

    @Test
    void queriesThanosAndDetectsCanarySignupConversionDrop(@TempDir Path tempDir) throws Exception {
        Path tokenFile = tempDir.resolve("token");
        Files.writeString(tokenFile, "sa-bearer-token-123");

        wireMock.stubFor(get(urlPathEqualTo("/api/v1/query"))
                .withHeader("Authorization", equalTo("Bearer sa-bearer-token-123"))
                .withQueryParam("query", containing("signup_attempts_total"))
                .willReturn(okJson("""
                        {"status":"success","data":{"resultType":"vector","result":[
                          {"metric":{"role":"stable"},"value":[1700000000,"1200"]},
                          {"metric":{"role":"canary"},"value":[1700000000,"320"]}
                        ]}}""")));
        wireMock.stubFor(get(urlPathEqualTo("/api/v1/query"))
                .withQueryParam("query", containing("signup_completed_total"))
                .willReturn(okJson("""
                        {"status":"success","data":{"resultType":"vector","result":[
                          {"metric":{"role":"stable"},"value":[1700000000,"504"]},
                          {"metric":{"role":"canary"},"value":[1700000000,"0"]}
                        ]}}""")));
        wireMock.stubFor(get(urlPathEqualTo("/api/v1/query"))
                .withQueryParam("query", containing("http_server_requests_seconds_count"))
                .willReturn(okJson("""
                        {"status":"success","data":{"resultType":"vector","result":[
                          {"metric":{"role":"stable"},"value":[1700000000,"2400"]},
                          {"metric":{"role":"canary"},"value":[1700000000,"640"]}
                        ]}}""")));

        PrometheusClient client = new PrometheusClient(
                Optional.of(wireMock.baseUrl()), 5, "", tokenFile.toString(), "30s",
                "signup_attempts_total", "signup_completed_total", 0.30, 30, MAPPER);

        String report = PrometheusDataAgent.gatherBusinessMetrics(
                client, "quarkus-demo", "app=quarkus-demo,role=stable", "app=quarkus-demo,role=canary");

        assertThat(report)
                .contains("=== PROMETHEUS BUSINESS METRICS (window 30s) ===")
                .contains("stable signupConversionRate=42.0% (504/1200")
                .contains("canary signupConversionRate=0.0% (0/320")
                .contains("SLO>=30.0%")
                .contains("BUSINESS ALERT: canary signup conversion regression detected");

        // Verify AnalysisGrader's deterministic checks parse the Prometheus report directly
        AnalysisGrader grader = new AnalysisGrader(null, false, 500);
        Map<String, Object> checks = grader.extractMetricChecks(report);
        assertThat(checks.get("canary_conversion_pct")).isEqualTo(0.0);
        assertThat((Double) checks.get("business_z_score")).isLessThan(-10.0);
        assertThat(checks.get("breaches").toString()).contains("business_conversion_below_slo");
    }

    @Test
    void prometheusHttpErrorDegradesGracefullyWithoutThrowing() {
        wireMock.stubFor(get(urlPathEqualTo("/api/v1/query"))
                .willReturn(serverError().withBody("thanos unavailable")));

        PrometheusClient client = new PrometheusClient(
                Optional.of(wireMock.baseUrl()), 2, "", "", "1m",
                "signup_attempts_total", "signup_completed_total", 0.30, 30, MAPPER);

        String report = PrometheusDataAgent.gatherBusinessMetrics(
                client, "quarkus-demo", "role=stable", "role=canary");
        assertThat(report).isEmpty();
    }

    @Test
    void labelSelectorPrefersRoleAndVariantKeys() {
        var role = PrometheusDataAgent.LabelSelector.parse("app=quarkus-demo,role=canary", "role", "canary");
        assertThat(role.key()).isEqualTo("role");
        assertThat(role.value()).isEqualTo("canary");

        var variant = PrometheusDataAgent.LabelSelector.parse("app=quarkus-demo,variant=b", "role", "canary");
        assertThat(variant.key()).isEqualTo("variant");
        assertThat(variant.value()).isEqualTo("b");
    }
}
