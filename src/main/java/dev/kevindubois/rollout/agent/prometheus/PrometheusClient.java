package dev.kevindubois.rollout.agent.prometheus;

import io.quarkus.arc.Unremovable;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Lightweight Prometheus / OpenShift Thanos Querier HTTP client for deterministic
 * PromQL instant queries ({@code GET /api/v1/query}). Trusts the OpenShift service
 * CA bundle and attaches the projected ServiceAccount bearer token when running on
 * cluster. Degrades gracefully when {@code observability.prometheus.url} is unset.
 */
@ApplicationScoped
@Unremovable
public class PrometheusClient {

    private final String baseUrl;
    private final Duration timeout;
    private final Path caCertPath;
    private final Path tokenPath;
    private final String queryWindow;
    private final String attemptsMetric;
    private final String completedMetric;
    private final double sloConversionRate;
    private final int minBusinessSample;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    @Inject
    public PrometheusClient(
            @ConfigProperty(name = "observability.prometheus.url", defaultValue = "") Optional<String> baseUrl,
            @ConfigProperty(name = "observability.prometheus.timeout-seconds", defaultValue = "5") int timeoutSeconds,
            @ConfigProperty(name = "observability.prometheus.ca-cert-path",
                    defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/service-ca.crt") String caCertPath,
            @ConfigProperty(name = "observability.prometheus.token-path",
                    defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/token") String tokenPath,
            @ConfigProperty(name = "observability.prometheus.window", defaultValue = "1m") String queryWindow,
            @ConfigProperty(name = "observability.business.attempts-metric",
                    defaultValue = "signup_attempts_total") String attemptsMetric,
            @ConfigProperty(name = "observability.business.completed-metric",
                    defaultValue = "signup_completed_total") String completedMetric,
            @ConfigProperty(name = "observability.business.slo-conversion-rate",
                    defaultValue = "0.30") double sloConversionRate,
            @ConfigProperty(name = "observability.business.min-sample", defaultValue = "30") int minBusinessSample,
            ObjectMapper mapper) {
        this(baseUrl.orElse("").trim(),
                Duration.ofSeconds(Math.max(1, timeoutSeconds)),
                caCertPath != null && !caCertPath.isBlank() ? Path.of(caCertPath) : null,
                tokenPath != null && !tokenPath.isBlank() ? Path.of(tokenPath) : null,
                queryWindow,
                attemptsMetric,
                completedMetric,
                sloConversionRate,
                minBusinessSample,
                mapper);
    }

    PrometheusClient(String baseUrl, Duration timeout, Path caCertPath, Path tokenPath,
                     String queryWindow, String attemptsMetric, String completedMetric,
                     double sloConversionRate, int minBusinessSample, ObjectMapper mapper) {
        this.baseUrl = baseUrl != null ? baseUrl.replaceAll("/+$", "") : "";
        this.timeout = timeout != null ? timeout : Duration.ofSeconds(5);
        this.caCertPath = caCertPath;
        this.tokenPath = tokenPath;
        this.queryWindow = queryWindow != null && !queryWindow.isBlank() ? queryWindow.trim() : "1m";
        this.attemptsMetric = attemptsMetric != null && !attemptsMetric.isBlank()
                ? attemptsMetric.trim() : "signup_attempts_total";
        this.completedMetric = completedMetric != null && !completedMetric.isBlank()
                ? completedMetric.trim() : "signup_completed_total";
        this.sloConversionRate = sloConversionRate;
        this.minBusinessSample = Math.max(1, minBusinessSample);
        this.mapper = mapper;
        this.httpClient = buildHttpClient(this.baseUrl, this.timeout, this.caCertPath);
    }

    public boolean enabled() {
        return !baseUrl.isBlank();
    }

    public String queryWindow() {
        return queryWindow;
    }

    public String attemptsMetric() {
        return attemptsMetric;
    }

    public String completedMetric() {
        return completedMetric;
    }

    public double sloConversionRate() {
        return sloConversionRate;
    }

    public int minBusinessSample() {
        return minBusinessSample;
    }

    /**
     * Executes an instant PromQL query against {@code /api/v1/query}.
     *
     * @param promql PromQL expression to evaluate
     * @return list of parsed vector samples, or empty if disabled or the query failed
     */
    public Optional<List<PrometheusSample>> query(String promql) {
        if (!enabled() || promql == null || promql.isBlank()) {
            return Optional.empty();
        }
        try {
            String encoded = URLEncoder.encode(promql, StandardCharsets.UTF_8);
            URI uri = URI.create(baseUrl + "/api/v1/query?query=" + encoded);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(timeout)
                    .header("Accept", "application/json");
            readBearerToken().ifPresent(token -> reqBuilder.header("Authorization", "Bearer " + token));

            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                Log.warnf("Prometheus query returned HTTP %d for '%s': %s",
                        resp.statusCode(), promql, truncate(resp.body(), 200));
                return Optional.empty();
            }

            JsonNode root = mapper.readTree(resp.body());
            if (!"success".equals(root.path("status").asString())) {
                Log.warnf("Prometheus query status='%s' for '%s': %s",
                        root.path("status").asString(), promql, root.path("error").asString());
                return Optional.empty();
            }

            JsonNode results = root.path("data").path("result");
            List<PrometheusSample> samples = new ArrayList<>();
            if (results.isArray()) {
                for (JsonNode item : results) {
                    Map<String, String> labels = new LinkedHashMap<>();
                    JsonNode metricNode = item.path("metric");
                    if (metricNode.isObject()) {
                        metricNode.properties().forEach(e -> labels.put(e.getKey(), e.getValue().asString()));
                    }
                    JsonNode valueNode = item.path("value");
                    if (valueNode.isArray() && valueNode.size() >= 2) {
                        String rawVal = valueNode.get(1).asString();
                        double parsed = parseDoubleOrNaN(rawVal);
                        if (Double.isFinite(parsed)) {
                            samples.add(new PrometheusSample(labels, parsed));
                        }
                    }
                }
            }
            return Optional.of(samples);
        } catch (Exception e) {
            Log.warnf("Prometheus query failed for '%s': %s", promql, e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<String> readBearerToken() {
        if (tokenPath == null || !Files.isReadable(tokenPath)) {
            return Optional.empty();
        }
        try {
            String token = Files.readString(tokenPath, StandardCharsets.UTF_8).trim();
            return token.isEmpty() ? Optional.empty() : Optional.of(token);
        } catch (Exception e) {
            Log.debugf("Could not read ServiceAccount token at %s: %s", tokenPath, e.getMessage());
            return Optional.empty();
        }
    }

    private static HttpClient buildHttpClient(String baseUrl, Duration timeout, Path caCertPath) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(timeout);
        if (baseUrl.startsWith("https://") && caCertPath != null && Files.isReadable(caCertPath)) {
            try {
                builder.sslContext(sslContextForPem(caCertPath));
                Log.infof("PrometheusClient: configured TLS trust using CA bundle %s", caCertPath);
            } catch (Exception e) {
                Log.warnf("PrometheusClient: failed to load CA bundle %s (%s); using default JVM truststore",
                        caCertPath, e.getMessage());
            }
        }
        return builder.build();
    }

    static SSLContext sslContextForPem(Path pemPath) throws Exception {
        byte[] pemBytes = Files.readAllBytes(pemPath);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(pemBytes));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        for (Certificate cert : certs) {
            ks.setCertificateEntry("service-ca-" + (i++), cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static double parseDoubleOrNaN(String raw) {
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s == null ? "" : s;
        }
        return s.substring(0, max) + "...";
    }
}
