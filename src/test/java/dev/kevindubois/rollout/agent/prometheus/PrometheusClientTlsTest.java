package dev.kevindubois.rollout.agent.prometheus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PrometheusClientTlsTest {

    @Test
    void loadsValidPemCaBundleIntoSslContext(@TempDir Path tempDir) throws Exception {
        Path certFile = tempDir.resolve("service-ca.crt");
        Path keyFile = tempDir.resolve("service-ca.key");
        Process p = new ProcessBuilder(
                "openssl", "req", "-x509", "-nodes", "-days", "1", "-newkey", "rsa:2048",
                "-keyout", keyFile.toString(), "-out", certFile.toString(),
                "-subj", "/CN=test-service-ca")
                .redirectErrorStream(true)
                .start();
        int exit = p.waitFor();
        assertThat(exit).as("openssl generated test cert").isZero();

        SSLContext ctx = PrometheusClient.sslContextForPem(certFile);
        assertThat(ctx).isNotNull();
        assertThat(ctx.getProtocol()).isEqualTo("TLS");
    }

    @Test
    void invalidPemThrowsInHelperAndFallsBackGracefullyInClient(@TempDir Path tempDir) throws Exception {
        Path badPem = tempDir.resolve("bad-ca.crt");
        Files.writeString(badPem, "not a valid pem certificate");

        assertThatThrownBy(() -> PrometheusClient.sslContextForPem(badPem))
                .isInstanceOf(Exception.class);

        // Constructing PrometheusClient with a bad CA path must fall back without crashing
        PrometheusClient client = new PrometheusClient(
                Optional.of("https://thanos-querier.example.invalid:9091"), 2,
                badPem.toString(), "", "1m",
                "signup_attempts_total", "signup_completed_total", 0.30, 30, new JsonMapper());
        assertThat(client.enabled()).isTrue();
    }
}
