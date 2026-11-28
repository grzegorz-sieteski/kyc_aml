package com.gs5.kycaml.risk.adapters.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CR-04, SR-09 (D-21; design addendum 2026-11-28 (2), item 4): the time-to-live of the key cache is the
 * configured {@code app.identity.key-cache-ttl}, set explicitly, not the library's five-minute default.
 * With a time-to-live of two seconds the key set is fetched again once those two seconds are over, so a
 * key the identity provider has revoked stops verifying tokens after the bound, not after the default.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.booking-centres.0de00000-0000-0000-0000-00000000000d=DE",
        "app.outbox.relay.poll-interval=PT1H",
        "app.identity.key-cache-ttl=PT2S"})
@Testcontainers
class IdentityKeyCacheIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static final TestTokens KEYS = TestTokens.generate("kid-cache");

    @DynamicPropertySource
    static void identity(DynamicPropertyRegistry registry) {
        var jwks = KEYS.serveJwks();
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> jwks);
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> TestTokens.ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.audiences", () -> TestTokens.AUDIENCE);
    }

    @LocalServerPort
    private int port;

    private int statusFor(String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/risk-profiles/C-CACHE"))
                .header("Authorization", "Bearer " + token).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    @DisplayName("the key set is fetched again once the configured time-to-live is over, and tokens keep verifying")
    void shouldFetchTheKeySetAgainAfterTheConfiguredTimeToLive() throws Exception {
        // Given
        var token = KEYS.sign(TestTokens.claims("AML_ANALYST_L2"));
        assertThat(statusFor(token)).as("the first token, with the first fetch").isEqualTo(404);
        var fetchesAfterTheFirstToken = KEYS.fetches.get();
        assertThat(fetchesAfterTheFirstToken).isPositive();

        // When / Then
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            assertThat(statusFor(token)).as("tokens keep verifying while the cache turns over").isEqualTo(404);
            assertThat(KEYS.fetches.get()).as("fetches of the key set, a time-to-live of PT2S")
                    .isGreaterThan(fetchesAfterTheFirstToken);
        });
    }
}
