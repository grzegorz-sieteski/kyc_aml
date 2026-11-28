package com.gs5.kycaml.risk.adapters.web;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CR-08, SR-05 (design addendum 2026-11-28 (2), item 2): the keys and the issuer are fetched or named over
 * HTTPS. A key set URI on plain {@code http://} lets whoever sits on the path hand the service its own keys,
 * and so any caller; a loopback host over {@code http://} is allowed because the tests serve their keys
 * there. The settings are validated like any other bound property: with Bean Validation, which is what
 * stops startup. The message names the setting and never prints the URL, which can carry a credential.
 */
class IdentitySettingsTest {

    private static final ValidatorFactory VALIDATORS = Validation.buildDefaultValidatorFactory();

    private static final String HTTPS_ISSUER = "https://login.microsoftonline.com/tenant/v2.0";
    private static final String HTTPS_KEYS = "https://login.microsoftonline.com/tenant/discovery/v2.0/keys";

    @AfterAll
    static void closeValidators() {
        VALIDATORS.close();
    }

    private static List<String> messagesFor(String issuer, String jwkSetUri) {
        return VALIDATORS.getValidator().validate(new IdentitySettings(issuer, List.of("api://kyc-aml"), jwkSetUri))
                .stream().map(violation -> violation.getMessage()).toList();
    }

    @Test
    @DisplayName("https issuer and https key set: no violation")
    void shouldAcceptHttpsSettings() {
        // Given / When
        var messages = messagesFor(HTTPS_ISSUER, HTTPS_KEYS);

        // Then
        assertThat(messages).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"http://127.0.0.1:9/keys", "http://localhost:8080/keys", "http://[::1]:8080/keys",
            "http://localhost/keys", "http://127.0.0.1/keys"})
    @DisplayName("a loopback host over http is accepted as the key set (the tests serve their keys there)")
    void shouldAcceptALoopbackKeySetOverHttp(String jwkSetUri) {
        // Given / When
        var messages = messagesFor(HTTPS_ISSUER, jwkSetUri);

        // Then
        assertThat(messages).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"http://localhost:9000/realm", "http://127.0.0.1:9000/realm"})
    @DisplayName("a loopback host over http is accepted as the issuer too")
    void shouldAcceptALoopbackIssuerOverHttp(String issuer) {
        // Given / When
        var messages = messagesFor(issuer, HTTPS_KEYS);

        // Then
        assertThat(messages).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "http://login.microsoftonline.com/tenant/discovery/v2.0/keys",
            "http://127.0.0.1.evil.example/keys",
            "http://localhost.evil.example/keys",
            "http://127.0.0.1@evil.example/keys",
            "http://evil.example/127.0.0.1",
            "http://evil.example/keys?next=http://localhost/",
            "http://[::2]/keys",
            "ftp://keys.example/jwks",
            "file:///etc/keys",
            "//keys.example/jwks",
            "keys.example/jwks",
            "http://svc:s3cret-password@keys.example/jwks"})
    @DisplayName("a key set that is not https, and not a loopback host over http, is refused; the message names the setting, not the URL")
    void shouldRefuseAKeySetThatIsNotHttps(String jwkSetUri) {
        // Given / When
        var messages = messagesFor(HTTPS_ISSUER, jwkSetUri);

        // Then
        assertThat(messages).as("violations for " + jwkSetUri).isNotEmpty()
                .allSatisfy(message -> assertThat(message).contains("jwk-set-uri")
                        .doesNotContain(jwkSetUri).doesNotContain("s3cret-password").doesNotContain("evil.example")
                        .doesNotContain("keys.example"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "http://login.microsoftonline.com/tenant/v2.0",
            "http://127.0.0.1.evil.example/realm",
            "http://localhost.evil.example/realm",
            "http://localhost@evil.example/realm",
            "https-not://login.microsoftonline.com/tenant/v2.0",
            "login.microsoftonline.com/tenant/v2.0",
            "http://svc:s3cret-password@login.example/tenant/v2.0"})
    @DisplayName("an issuer that is not https, and not a loopback host over http, is refused; the message names the setting, not the URL")
    void shouldRefuseAnIssuerThatIsNotHttps(String issuer) {
        // Given / When
        var messages = messagesFor(issuer, HTTPS_KEYS);

        // Then
        assertThat(messages).as("violations for " + issuer).isNotEmpty()
                .allSatisfy(message -> assertThat(message).contains("issuer-uri")
                        .doesNotContain(issuer).doesNotContain("s3cret-password").doesNotContain("evil.example")
                        .doesNotContain("login.example"));
    }

    @Test
    @DisplayName("a blank setting is still refused by name, and one violation does not hide the other setting")
    void shouldRefuseEachSettingByItsOwnName() {
        // Given / When
        var messages = messagesFor("http://login.microsoftonline.com/tenant/v2.0", "http://keys.example/jwks");

        // Then
        assertThat(messages).anySatisfy(message -> assertThat(message).contains("issuer-uri"))
                .anySatisfy(message -> assertThat(message).contains("jwk-set-uri"));
    }
}
