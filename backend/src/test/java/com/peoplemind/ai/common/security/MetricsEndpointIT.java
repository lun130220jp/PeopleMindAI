package com.peoplemind.ai.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.peoplemind.ai.support.AbstractIntegrationTest;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

/**
 * AUD-B1 / AUD-B5 against the real servlet stack: who may read {@code /actuator/prometheus}.
 *
 * <p>The context runs with {@code spring.main.cloud-platform=kubernetes}, where Spring Boot would enable the
 * container's forwarded-header handling automatically. The requests are sent to a non-loopback address of this
 * host, so the server sees a non-loopback peer, exactly like another workload on the network.
 */
@TestPropertySource(properties = {"spring.main.cloud-platform=kubernetes",
        "peoplemind.metrics.scrape-token=it-only-scrape-token",
        // Spring Boot tests switch metric exporters off by default; this test needs the real Prometheus endpoint
        "management.prometheus.metrics.export.enabled=true"})
class MetricsEndpointIT extends AbstractIntegrationTest {

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    static Optional<String> nonLoopbackIpv4() throws Exception {
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp() || ni.isLoopback()) {
                continue;
            }
            for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
                    return Optional.of(a.getHostAddress());
                }
            }
        }
        return Optional.empty();
    }

    HttpResponse<String> get(String host, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10)).GET();
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void onlyTheScrapeTokenOrLoopbackMayReadMetrics() throws Exception {
        Optional<String> ip = nonLoopbackIpv4();
        assumeTrue(ip.isPresent(), "no non-loopback IPv4 address on this host");
        String remote = ip.get();

        HttpResponse<String> anonymous = get(remote, Map.of());
        assertThat(anonymous.statusCode()).isIn(401, 403);
        assertThat(anonymous.body()).doesNotContain("jvm_");

        // AUD-B5: a forged forwarded header must not turn a network peer into "loopback"
        for (Map<String, String> forged : java.util.List.of(Map.of("X-Forwarded-For", "127.0.0.1"),
                Map.of("Forwarded", "for=127.0.0.1"), Map.of("X-Real-IP", "127.0.0.1"))) {
            HttpResponse<String> r = get(remote, forged);
            assertThat(r.statusCode()).as(forged.toString()).isIn(401, 403);
            assertThat(r.body()).doesNotContain("jvm_");
        }

        assertThat(get(remote, Map.of("Authorization", "Bearer wrong-token")).statusCode()).isIn(401, 403);
        assertThat(get(remote, Map.of("Authorization", "Basic aXQ6aXQ=")).statusCode()).isIn(401, 403);

        HttpResponse<String> scraper = get(remote, Map.of("Authorization", "Bearer it-only-scrape-token"));
        assertThat(scraper.statusCode()).isEqualTo(200);
        assertThat(scraper.body()).contains("jvm_");

        // the smoke test / operator path: loopback inside the container
        HttpResponse<String> local = get("127.0.0.1", Map.of());
        assertThat(local.statusCode()).isEqualTo(200);
    }
}
