package com.gs5.kycaml.risk.adapters.web;

import com.gs5.kycaml.risk.adapters.access.AuthenticatedCaller;
import com.gs5.kycaml.shared.kernel.ActorContext;
import com.gs5.kycaml.shared.kernel.ActorRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CR-01, SR-02 (D-15, D-23; design addendum 2026-11-28 (2), item 1): the role claim yields a caller only
 * when it holds exactly one value and that value is the name of an {@link ActorRole}. A role of another
 * application, beside it or instead of it, is not ignored: the token identifies nobody.
 */
class CallerClaimsTest {

    private static final String DE_CENTRE = "0de00000-0000-0000-0000-00000000000d";

    private final CallerClaims claims = new CallerClaims("oid", "roles", "booking_centre");

    private Optional<ActorContext> callerWithRoles(Object roles) {
        var token = Jwt.withTokenValue("t").header("alg", "RS256").claim("oid", "actor-1")
                .claim("booking_centre", DE_CENTRE).claim("roles", roles).build();
        return claims.callerOf(token).map(AuthenticatedCaller::actor);
    }

    private static ActorContext caller(ActorRole role) {
        return new ActorContext(UUID.fromString(DE_CENTRE), "actor-1", role);
    }

    static Stream<Arguments> onlyOneRoleOfThisService() {
        return Stream.of(
                Arguments.of("a list of one", List.of("MLRO"), ActorRole.MLRO),
                Arguments.of("a single string", "AML_ANALYST_L2", ActorRole.AML_ANALYST_L2),
                Arguments.of("a list of one, the front office", List.of("FRONT_OFFICE"), ActorRole.FRONT_OFFICE));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("onlyOneRoleOfThisService")
    @DisplayName("exactly one value, and it is a role of this service: that is the caller")
    void shouldIdentifyACallerWhoseOnlyRoleIsOurs(String shape, Object roles, ActorRole expected) {
        // Given / When
        var identified = callerWithRoles(roles);

        // Then
        assertThat(identified).isEqualTo(Optional.of(caller(expected)));
    }

    static Stream<Arguments> everythingElse() {
        return Stream.of(
                Arguments.of("our role beside a role of another application", List.of("MLRO", "Directory.Read")),
                Arguments.of("our role after two roles of other applications",
                        List.of("Directory.Read", "MLRO", "SomeOtherApp.Admin")),
                Arguments.of("a role of another application, alone, as text", "Directory.Read"),
                Arguments.of("a role of another application, alone, in a list", List.of("Directory.Read")),
                Arguments.of("two roles of this service", List.of("MLRO", "AML_ANALYST_L1")),
                Arguments.of("an empty list", List.of()),
                Arguments.of("an empty text", ""),
                Arguments.of("our role in another case", List.of("mlro")),
                Arguments.of("our role with a space", List.of(" MLRO")),
                Arguments.of("our role beside a number", List.of("MLRO", 7)),
                Arguments.of("a number", 7),
                Arguments.of("a boolean", true),
                Arguments.of("an object", Map.of("MLRO", "MLRO")));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("everythingElse")
    @DisplayName("any other role claim identifies nobody: another application's role is not ignored, it refuses the token")
    void shouldIdentifyNobodyWhenTheRoleClaimIsAnythingElse(String shape, Object roles) {
        // Given / When
        var identified = callerWithRoles(roles);

        // Then
        assertThat(identified).isEmpty();
    }

    @Test
    @DisplayName("a token with no role claim identifies nobody")
    void shouldIdentifyNobodyWithoutARoleClaim() {
        // Given
        var token = Jwt.withTokenValue("t").header("alg", "RS256").claim("oid", "actor-1")
                .claim("booking_centre", DE_CENTRE).build();

        // When
        var identified = claims.callerOf(token);

        // Then
        assertThat(identified).isEmpty();
    }
}
