package com.gs5.kycaml.risk.adapters.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CR-07 (design addendum 2026-11-28 (2), item 6): the second guard of the decoder, tested on its own. Each
 * refusal below breaks exactly one check, so removing that check, and no other, turns its test red: the
 * issuer comparison, the "issuer configured" test, the audience intersection, and the requirement of
 * {@code exp}. (A check that audiences are configured is implied by the intersection: an empty set shares
 * nothing with any token, so no separate test can tell it apart; it is a redundant guard, not a tested one.) The accepted token is the control that proves the validator is
 * not simply refusing everything.
 */
class ConfiguredIdentityValidatorTest {

    private static final String ISSUER = "https://login.microsoftonline.com/tenant/v2.0";
    private static final String AUDIENCE = "api://kyc-aml";

    private static ConfiguredIdentityValidator validatorFor(String issuer, List<String> audiences) {
        return new ConfiguredIdentityValidator(new IdentitySettings(issuer, audiences,
                "https://login.microsoftonline.com/tenant/discovery/v2.0/keys"));
    }

    private static Jwt.Builder token() {
        return Jwt.withTokenValue("t").header("alg", "RS256").subject("someone")
                .issuer(ISSUER).audience(List.of(AUDIENCE)).expiresAt(Instant.now().plusSeconds(600));
    }

    private static List<String> describe(OAuth2TokenValidatorResult result) {
        return result.getErrors().stream().map(error -> error.getErrorCode() + ": " + error.getDescription()).toList();
    }

    private static boolean accepts(ConfiguredIdentityValidator validator, Jwt token) {
        return !validator.validate(token).hasErrors();
    }

    @Test
    @DisplayName("control: a token of the configured issuer, for a configured audience, with an expiry, is accepted")
    void shouldAcceptATokenOfTheIssuerForTheAudienceThatExpires() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var result = validator.validate(token().build());

        // Then
        assertThat(result).isEqualTo(OAuth2TokenValidatorResult.success());
    }

    @Test
    @DisplayName("control: one audience of several is enough, wherever it stands in either list")
    void shouldAcceptATokenForOneOfSeveralAudiences() {
        // Given
        var validator = validatorFor(ISSUER, List.of("api://other", AUDIENCE));

        // When
        var accepted = accepts(validator, token().audience(List.of("api://unrelated", AUDIENCE)).build());

        // Then
        assertThat(accepted).isTrue();
    }

    @Test
    @DisplayName("a token of another issuer is refused")
    void shouldRefuseATokenOfAnotherIssuer() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var result = validator.validate(token().issuer("https://login.microsoftonline.com/other/v2.0").build());

        // Then
        assertThat(result.hasErrors()).isTrue();
    }

    @Test
    @DisplayName("a token with no issuer is refused")
    void shouldRefuseATokenWithNoIssuer() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var result = validator.validate(token().claims(claims -> claims.remove("iss")).build());

        // Then
        assertThat(result.hasErrors()).isTrue();
    }

    @Test
    @DisplayName("an issuer that is not configured accepts no token, not even one that names no issuer or an empty one")
    void shouldRefuseEveryTokenWhenNoIssuerIsConfigured() {
        // Given
        var validator = validatorFor("", List.of(AUDIENCE));

        // When / Then
        assertThat(accepts(validator, token().claims(claims -> claims.remove("iss")).build()))
                .as("a token with no issuer").isFalse();
        assertThat(accepts(validator, token().claims(claims -> claims.put("iss", "")).build()))
                .as("a token with an empty issuer").isFalse();
        assertThat(accepts(validator, token().build())).as("a token with an issuer").isFalse();
    }

    @Test
    @DisplayName("a token for another audience is refused")
    void shouldRefuseATokenForAnotherAudience() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var result = validator.validate(token().audience(List.of("api://someone-else", "api://another")).build());

        // Then
        assertThat(result.hasErrors()).isTrue();
    }

    @Test
    @DisplayName("a token with no audience is refused")
    void shouldRefuseATokenWithNoAudience() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var result = validator.validate(token().claims(claims -> claims.remove("aud")).build());

        // Then
        assertThat(result.hasErrors()).isTrue();
    }

    @Test
    @DisplayName("no configured audience accepts no token, not even one that names no audience")
    void shouldRefuseEveryTokenWhenNoAudienceIsConfigured() {
        // Given
        var validator = validatorFor(ISSUER, List.of());

        // When / Then
        assertThat(accepts(validator, token().build())).as("a token with an audience").isFalse();
        assertThat(accepts(validator, token().claims(claims -> claims.remove("aud")).build()))
                .as("a token with no audience").isFalse();
    }

    @Test
    @DisplayName("a token that does not expire is refused")
    void shouldRefuseATokenWithNoExpiry() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var result = validator.validate(token().claims(claims -> claims.remove("exp")).build());

        // Then
        assertThat(result.hasErrors()).isTrue();
    }

    @Test
    @DisplayName("the refusal never says why: one constant error, whichever check failed")
    void shouldGiveOneConstantErrorWhicheverCheckFailed() {
        // Given
        var validator = validatorFor(ISSUER, List.of(AUDIENCE));

        // When
        var wrongIssuer = validator.validate(token().issuer("https://elsewhere.example/").build());
        var wrongAudience = validator.validate(token().audience(List.of("api://x")).build());
        var noExpiry = validator.validate(token().claims(claims -> claims.remove("exp")).build());

        // Then
        assertThat(describe(wrongIssuer)).hasSize(1);
        assertThat(describe(wrongAudience)).isEqualTo(describe(wrongIssuer));
        assertThat(describe(noExpiry)).isEqualTo(describe(wrongIssuer));
    }
}
