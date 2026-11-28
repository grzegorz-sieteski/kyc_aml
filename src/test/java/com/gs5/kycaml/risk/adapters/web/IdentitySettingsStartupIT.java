package com.gs5.kycaml.risk.adapters.web;

import com.gs5.kycaml.KycAmlApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * I-01 (D-13): an identity setting that is present but empty must stop the service from starting. Left
 * alone, Spring Boot starts and simply drops the issuer or audience check, so a token issued for another
 * application, or by another tenant, would identify a caller.
 */
@Testcontainers
class IdentitySettingsStartupIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static final String JWT = "spring.security.oauth2.resourceserver.jwt.";

    private static final String TTL = "app.identity.key-cache-ttl";

    private static String[] arguments(String emptied) {
        return argumentsWith(emptied == null ? null : JWT + emptied, "");
    }

    /** The service's arguments, with one property set to a value (the empty string empties it). */
    private static String[] argumentsWith(String property, String value) {
        var arguments = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.user=" + POSTGRES.getUsername(),
                "--spring.flyway.password=" + POSTGRES.getPassword(),
                "--app.outbox.relay.poll-interval=PT1H"));
        if (property != null) {
            arguments.add("--" + property + "=" + value);
        }
        return arguments.toArray(String[]::new);
    }

    private static String messagesOf(Throwable failure) {
        var text = new StringBuilder();
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            text.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage()).append('\n');
        }
        return text.toString();
    }

    @Test
    @DisplayName("control: with all three settings present the service starts")
    void shouldStartWithAllSettings() {
        try (var context = new SpringApplicationBuilder(KycAmlApplication.class).run(arguments(null))) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @ParameterizedTest(name = "{0} empty")
    @CsvSource(delimiter = '|', value = {
            "issuer-uri | spring.security.oauth2.resourceserver.jwt.issuer-uri (ISSUER_URI) must be set and not blank",
            "audiences | spring.security.oauth2.resourceserver.jwt.audiences (TOKEN_AUDIENCE) must name at least one audience",
            "jwk-set-uri | spring.security.oauth2.resourceserver.jwt.jwk-set-uri (JWK_SET_URI) must be set and not blank"})
    @DisplayName("an empty issuer, audience or key set URI stops startup, and the failure carries that constraint's own message (CR-07)")
    void shouldRefuseToStartWithAnEmptySetting(String setting, String message) {
        var failure = catchThrowable(() ->
                new SpringApplicationBuilder(KycAmlApplication.class).run(arguments(setting)).close());

        assertThat(failure).as("startup with an empty " + setting).isNotNull();
        assertThat(messagesOf(failure)).contains(message);
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "issuer-uri, http://login.example.com/tenant/v2.0",
            "jwk-set-uri, http://keys.example.com/jwks",
            "jwk-set-uri, ftp://keys.example.com/jwks"})
    @DisplayName("CR-08, SR-05: an issuer or key set URI that is not https, and not a loopback host, stops startup, and the failure names the setting")
    void shouldRefuseToStartWithAnInsecureUri(String setting, String value) {
        var failure = catchThrowable(() ->
                new SpringApplicationBuilder(KycAmlApplication.class).run(argumentsWith(JWT + setting, value)).close());

        assertThat(failure).as("startup with " + setting + "=" + value).isNotNull();
        assertThat(messagesOf(failure)).contains(setting);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"http://127.0.0.1:9/keys", "http://localhost:9/keys", "http://[::1]:9/keys",
            "https://keys.example.com/jwks"})
    @DisplayName("control: a loopback key set over http, or any https key set, starts (the key set is fetched on the first token, not at startup)")
    void shouldStartWithAnAcceptableKeySetUri(String value) {
        try (var context = new SpringApplicationBuilder(KycAmlApplication.class)
                .run(argumentsWith(JWT + "jwk-set-uri", value))) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"", "PT5M1S", "PT6M", "PT1H", "P1D", "PT0S", "-PT1S", "PT0.999S", "PT0.002S"})
    @DisplayName("CR-04, SR-09, CR-11, SR-12 (D-21): a key cache time-to-live that is missing, below PT1S or above PT5M stops startup, and the failure names app.identity.key-cache-ttl")
    void shouldRefuseToStartWithoutAKeyCacheTimeToLiveOfFiveMinutesAtMost(String value) {
        var failure = catchThrowable(() ->
                new SpringApplicationBuilder(KycAmlApplication.class).run(argumentsWith(TTL, value)).close());

        assertThat(failure).as("startup with " + TTL + "='" + value + "'").isNotNull();
        assertThat(messagesOf(failure)).contains(TTL);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PT5M", "PT300S", "PT1M", "PT1S"})
    @DisplayName("control: a key cache time-to-live of PT5M or less starts, PT5M itself included")
    void shouldStartWithAKeyCacheTimeToLiveOfFiveMinutesAtMost(String value) {
        try (var context = new SpringApplicationBuilder(KycAmlApplication.class).run(argumentsWith(TTL, value))) {
            assertThat(context.isRunning()).isTrue();
        }
    }
}
